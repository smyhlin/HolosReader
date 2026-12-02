# Evaluation: Native vs. Readium Kotlin vs. foliate-js EPUB Rendering Paths (#182)

- **Issue:** [smyhlin/HolosReader#182](https://github.com/smyhlin/HolosReader/issues/182)
- **Baseline Commit:** `58565088ad0bc4fd5b575dd769fff4808a4705b8` (`dev`)
- **Shared Corpus:** `docs/epub-support-matrix.md` (`FIX-01`–`FIX-22`) & `EpubCompatibilityCorpusTest.kt` (#183)
- **Decision Status:** **Architectural & Corpus Evaluation Complete** (Device-level older-Android scroll/RSS/TalkBack profiling remains tracked under [#188](https://github.com/smyhlin/HolosReader/issues/188) and is explicitly separated below).

## 1. Executive Decision

**Keep the Native `EpubStreamingParser` + `ReaderBlock` + Framework `ListView` path as HolosReader's default reflowable and TTS reading engine.**

- **Readium Kotlin Toolkit (`org.readium.kotlin-toolkit`):** **Rejected for core adoption.** `readium-navigator` mandates AndroidX (`androidx.fragment`, `androidx.appcompat`, `androidx.viewpager2`, `androidx.webkit`, `androidx.media3`), which directly violates HolosReader's hard `android.useAndroidX=false` constraint (`AGENTS.md` §1) and adds ~10–15 MB + 30+ transitive dependencies to an app that currently ships with only `:holos-onnx` and `org.jsoup:jsoup:1.21.2`.
- **`foliate-js` (MIT, bundled offline inside framework `android.webkit.WebView`):** **Approved only as a strictly opt-in, isolated fallback renderer** if fixed-layout EPUBs (`#211`), MathML, or vertical-CJK/complex CSS (`#185`) earn dedicated prioritization—never as a replacement for the default reflowable/TTS path.

## 2. Side-by-Side Comparison Against the #183 Corpus & Project Constraints

| Evaluation Axis | Native (`EpubStreamingParser` + `ReaderBlock`) | Readium Kotlin Toolkit (BSD-3-Clause) | `foliate-js` in Framework `WebView` (MIT) |
| --- | --- | --- | --- |
| **Framework Constraint (`android.useAndroidX=false`)** | **Compliant** (100% Android Framework APIs) | **Blocked** (requires AndroidX Fragment/AppCompat/WebKit/Media3) | **Compliant** (uses `android.webkit.WebView` directly, zero AndroidX) |
| **APK & Dependency Impact** | **0 added bytes** (`jsoup:1.21.2` only) | **High** (+10–15 MB, ~30+ transitive deps, R8 rules) | **Low** (+~150–250 KB minified JS/CSS in `assets/`, 0 Gradle deps) |
| **OPF 2/3.3, NCX, Nav, Fallbacks, Damaged Recovery (`FIX-01`–`FIX-04`, `FIX-08`, `FIX-13`–`FIX-14`)** | **Supported & CI-verified** (`StrictEpubValidator`, fail-closed DRM vs font obfuscation) | **Supported** (mature OPF/OCF parser) | **Supported** (JS parser in WebView; cannot run in pure-JVM `:app:testDiagnosticUnitTest`) |
| **CSS Cascade, Vertical CJK, Ruby, MathML (`FIX-12`, `FIX-17`, `FIX-18`)** | **Partial / Unsupported** (`<style>` stripped; `<ruby>`/`<math>` flattened) | **High** (Chromium CSS/MathML/writing-mode inside WebView) | **High** (Chromium CSS/MathML/writing-mode + paginator inside WebView) |
| **Fixed Layout & Paginated Spreads (`FIX-19`, `FIX-20`)** | **Unsupported** (vertical reflow scroll only) | **Supported** (FXL + reflow pagination) | **Supported** (FXL + reflow pagination + RTL progression) |
| **Bidirectional Text & Mixed Scripts (`FIX-16`)** | **Partial** (`lang`/`dir`/`langSpans` + `View.TEXT_DIRECTION_RTL`) | **High** (full CSS `unicode-bidi` / Chromium shaping) | **High** (full CSS `unicode-bidi` / Chromium shaping) |
| **6,000-Chapter Serial Performance (JVM Baseline)** | **Measured: `72.01–91.85 ms` package parse; `1.62–4.13 ms` random read of ch 1, 3000, 6000** (1.63 MB synthetic EPUB) | High initial `Publication` model + WebView startup overhead (~300–800 ms + WebView process spawn) | WebView process spawn (~300–700 ms) + JS ZIP/OPF parsing over bridge |
| **Memory & Older Android Device Impact (API 29/30)** | **Low** (~15–30 MB heap; 1 `ListView` recycling window, 4 MP bounded image decode) | **High** (+40–80 MB Chromium renderer process RSS; OOM risk alongside ONNX TTS models) | **High** (+40–80 MB Chromium renderer process RSS alongside ONNX TTS models) |
| **Source Anchors & `PublicationLocator` (`FIX-09`, `FIX-10`)** | **Exact** (`href`, `occ`, `blockIndex`, UTF-16 offsets, quote relocation) | Readium CFI / Progression JSON (requires bidirectional translation to `PublicationLocator`) | CFI / DOM Range (requires JS bridge translation to `PublicationLocator`) |
| **TTS Narration Alignment (`NarrationPlan` + Frame Timing)** | **Direct 1-to-1** (`ReaderBlock.index` + UTF-16 sentence offsets drive live highlight & `AudioCacheRecipe` v4) | **Indirect** (DOM range highlighting via injected JS; breaks direct `ReaderBlock` parity) | **Indirect** (JS highlight injection; latency & desync risk during background/screen-off resume) |
| **TalkBack & Selection Accessibility (`FIX-22`)** | **Native** (standard Android `TextView`/`ListView` nodes, headings, custom actions) | WebView virtual accessibility tree (known focus-jump quirks on API 29–31) | WebView virtual accessibility tree (requires careful ARIA/focus sync with native chrome) |
| **Privacy & Local-Only Policy** | **Guaranteed** (no network stack in reader; `<script>` stripped) | Local HTTP/asset server required; must disable remote loads | Must intercept `shouldInterceptRequest` fail-closed (block all `http://`/`https://`, disable cookies/storage) |

## 3. Reproducible 6,000-Chapter Benchmark Evidence

Executed deterministically in CI via `EpubCompatibilityCorpusTest.benchmarkSynthetic6000ChapterEpubParseAndRandomChapterAccess` on `58565088` (HomePC, OpenJDK 17.0.21.1, `:app:testDiagnosticUnitTest`):

- **Fixture:** Synthetic 6,000-chapter EPUB 3.3 archive (`1,626,587` bytes, 6,000 manifest items, 6,000 spine `itemref`s, 6,000 `nav.xhtml` TOC entries).
- **Package Parse (`EpubStreamingParser.parsePackage`):** `91.85 ms` (cold) / `72.01 ms` (warm).
- **Random Chapter Access (`parseChapterWithAnchors` for chapters `1`, `3000`, `6000`):** `4.13 ms` (cold) / `1.62 ms` (warm).
- **Narration Plan:** Verified `NarrationPlan.spokenBlockIds` on chapter 6,000 without loading intermediate chapters into memory.

**Residual Device Evidence Boundary:** Real-device first-open time, scroll frame latency, RSS with active ONNX TTS, and TalkBack traversal on an older physical/virtual Android 10–11 device are tracked under [#188](https://github.com/smyhlin/HolosReader/issues/188) and must be measured before changing any rendering default.

## 4. Adapter Contract (If an Opt-In `foliate-js` WebView Renderer Is Ever Added)

To preserve HolosReader's native narration, `PublicationLocator`, and offline audio cache without coupling the app to a WebView:

1. **Boundary Interface (`PublicationRenderer`):**
   - `openChapter(spineIndex: Int, locator: PublicationLocator?)`
   - `captureCurrentLocator(): PublicationLocator` (maps DOM visible range back to `href`, `occ`, `anchorId`, and `quote` + `prefixContext`/`suffixContext` so bookmarks and sync remain 100% schema-compatible with `PublicationLocator.CURRENT_SCHEMA_VERSION = 1`).
   - `highlightSpokenRange(blockIndex: Int, utf16Start: Int, utf16End: Int)` (best-effort visual highlight while `EpubStreamingParser` + `NarrationPlan` remain the **sole source of truth** for TTS text and `AudioCacheRecipe` v4 hashes).
2. **Privacy & Security Hardening:**
   - Bundle `foliate-js` strictly in `app/src/main/assets/foliate/`.
   - Serve EPUB ZIP entries solely through a custom in-memory `WebViewClient.shouldInterceptRequest` handler on a synthetic origin (`https://holos.local/`); return `403` for all external hosts, disable `allowFileAccess`, `allowContentAccess`, geolocation, and third-party cookies.
3. **Narration Safety:**
   - Never extract TTS text from WebView DOM; always feed `TtsPlaybackController` from `EpubStreamingParser.parseChapterWithAnchors` so offline audio caches, G2P stress overrides, and sentence timing sidecars remain invariant regardless of visual renderer.

## 5. Migration & Rollback Plan

- **Default:** Native `ListView` (`ReaderActivity`) stays the unconditional default for all reflowable books.
- **Opt-In Gate:** Any future `foliate-js` renderer must ship behind a per-book / settings toggle (`ReaderPreferences.experimentalWebViewRenderer`, default `false`), offered only for books declaring `rendition:layout=pre-paginated`, MathML, or vertical writing mode.
- **Zero-Cost Rollback:** Because `BookDatabase`, `PublicationLocator`, `BookSearchIndex`, and `AudioCacheRecipe` are never altered by the visual renderer, disabling the flag (or tapping *"Switch to Native Reader"*) immediately restores the native view at the same `PublicationLocator` with zero data migration or cache invalidation.

## 6. References

- [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit)
- [foliate-js](https://github.com/johnfactotum/foliate-js)
- [EPUB 3.3 Specification](https://www.w3.org/TR/epub-33/) & [EPUB Reading Systems 3.3](https://www.w3.org/TR/epub-rs-33/)
- HolosReader `docs/epub-support-matrix.md` (#183) & `AGENTS.md`
