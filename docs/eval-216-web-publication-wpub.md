# Evaluation: Portable Web Publication & Packaged Web Book Support (#216)

- **Issue:** [smyhlin/HolosReader#216](https://github.com/smyhlin/HolosReader/issues/216)
- **Baseline Commit:** `58565088ad0bc4fd5b575dd769fff4808a4705b8` (`dev`)
- **Decision Status:** **Decision-Complete (Ready to Close on Merge)** — Scopes manifest ingestion as a bounded, user-approved offline conversion extension of existing Reviewed Web Import (`docs/WEB_IMPORT.md`) while explicitly deferring a live browser/scripted WPUB runtime.

## 1. Current Baseline in HolosReader

HolosReader already provides a zero-AndroidX, privacy-preserving web ingestion stack (`docs/WEB_IMPORT.md`, `WebArticle.kt`, `WebArticleReview.kt`, `WebFeed.kt`, `OpdsJsonCatalog.kt`):
- **Single & Multi-Page Reviewed Web Import:** Accepts up to 5 static HTTPS URLs in reading order, previews extracted headings/paragraphs/quotes/lists, strips scripts, blocks third-party image/tracker fetches, enforces HTTPS-only bounded redirects, and compiles a local offline EPUB with SHA-256 deduplication.
- **Feed Subscriptions:** Supports RSS 2.0, Atom, and JSON Feed 1/1.1 with explicit user-initiated refresh, `ETag`/`Last-Modified` validators, and zero background network activity on open.
- **OPDS 2.0 (`OpdsJsonCatalog.kt`):** Already parses Readium Web Publication Manifest (RWPM) JSON structures for catalog navigation and acquisitions.

## 2. Format Scope: W3C Publication Manifest vs. RWPM vs. Packaged LPF

| Standard | Structure | Fit for HolosReader | Decision |
| --- | --- | --- | --- |
| **W3C Publication Manifest** (`application/ld+json` / `<link rel="publication">`) | JSON-LD `name`, `author`, `readingOrder` (ordered URLs), `resources`, `url` | High when static HTML chapters are referenced over HTTPS | **Approve as bounded import-to-EPUB** (opt-in via Reviewed Web Import) |
| **Readium Web Publication Manifest (RWPM)** (`application/webpub+json`) | JSON `metadata`, `readingOrder`, `resources`, `toc`, `links` | Very high — aligns directly with existing `OpdsJsonCatalog.kt` JSON conventions | **Approve as bounded import-to-EPUB** |
| **Lightweight Packaging Format (LPF / `.lpf` / `.webpub`)** | ZIP archive with `publication.json` or `manifest.json` + local HTML/assets | High for offline-only archives; zero network required | **Approve as local conversion-only** in `BookImportRegistry` (defer implementation to follow-up PR) |
| **Interactive / Scripted Web Books** (SPA JS apps, live `<video>`/`<audio>`, remote CSS/font CDNs) | Requires Chromium/WebView JS runtime and live network | Conflicts with HolosReader's offline, zero-script, zero-tracker, native `ReaderBlock` + TTS architecture | **Unsupported (Report explicitly in preview)** |

## 3. Acceptance Criteria Design & Policy Boundaries

### 3.1 Manifest Validation & Declared Reading Order
- Validate JSON syntax and required fields (`readingOrder` non-empty array of valid relative or HTTPS URLs; `metadata.title` or `name` fallback to host/filename).
- Reject invalid manifests fail-closed before any chapter fetch: malformed JSON, empty `readingOrder`, non-HTTPS remote URLs (e.g., `http://`, `file://`, `javascript:`, `data:` in remote manifests), path-traversal (`../`) in local `.webpub`/`.lpf` packages, or duplicate canonical URLs in `readingOrder`.
- Preserve declared `readingOrder` as EPUB 3 spine order (`<itemref>`) and map `toc` (or chapter headings when `toc` is absent) into `nav.xhtml`.

### 3.2 Mixed Local & Remote Resources + Resource Privacy Policy
- **Local-First, Zero Silent Fetches:** Opening a packaged `.webpub`/`.lpf` or an imported web book MUST make **zero** network requests.
- **Explicit User Consent for Acquisition:** When importing a remote manifest URL via `Library → Add Book → From web URL`, show a review screen listing:
  1. Publication title, author, manifest source URL, and declared chapter count.
  2. Capability warnings for unsupported features detected in the manifest (`<script>`, `application/javascript`, `video/*`, `audio/*`, or cross-origin `resources`).
  3. Explicit user confirmation before fetching chapters.
- **Bounded Fetching:** Enforce hard caps per import: max chapters (e.g., `<= 100` user-confirmed chapters, vs. 5 for ad-hoc URL paste), per-chapter byte cap, total publication byte cap, HTTPS-only redirects (`<= 5` hops), explicit request timeout, and cancellation support. Remote images/stylesheets are skipped by default unless explicitly opted in and bounded by the same host/size budget.

### 3.3 Offline Replay, Version Changes, & Preserving Existing Behavior
- **Offline Replay:** Once approved and packaged into a local EPUB 3 file, reading, search, bookmarks (`PublicationLocator`), and TTS (`NarrationPlan`) work 100% offline identically to any other EPUB.
- **Version / Revision Changes:** Compute `contentSha256` over the compiled publication (and store the manifest URL + `ETag`/`Last-Modified` or `dcterms:modified` metadata). Re-importing an unchanged manifest opens the existing book; re-importing a revised manifest creates a new edition (or prompts the user) without silently overwriting existing annotations or reading position.
- **Preservation of Single-Article Flow:** Existing single-URL and up-to-5-URL static page capture in `WebArticle.kt` / `WebArticleReview.kt` remains completely untouched; manifest mode triggers only when the fetched URL returns `application/webpub+json`, `application/ld+json` with `readingOrder`, or HTML linking `<link rel="publication">`.

## 4. Verification Contract for Follow-Up Implementation

Any future implementation PR must include deterministic pure-JVM unit tests (using `java.net.ServerSocket`, per `AGENTS.md` §8) covering:
1. Valid multi-document RWPM & W3C Publication Manifest → ordered multi-chapter EPUB passing `StrictEpubValidator`.
2. Mixed local/remote resource handling: local `.webpub` blocks all remote URLs; remote manifest blocks `http://` / `file://` / cross-origin tracker assets without consent.
3. Invalid manifests (malformed JSON, empty `readingOrder`, cyclic/excessive redirects, oversized body) fail closed cleanly with actionable UI messages.
4. Version change: identical re-import deduplicates; modified chapter text produces a distinct `contentSha256` without clobbering the prior book.
5. Capability reporting: manifests referencing JS/audio/video surface explicit unsupported-media warnings in the review summary.
6. Regression check: existing single-article and 5-page `WebArticle` tests continue passing unchanged.

## 5. References

- [W3C Publication Manifest](https://www.w3.org/TR/pub-manifest/)
- [Readium Web Publication Manifest (RWPM)](https://github.com/readium/webpub-manifest)
- [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit)
- HolosReader `docs/WEB_IMPORT.md` & `OpdsJsonCatalog.kt`
