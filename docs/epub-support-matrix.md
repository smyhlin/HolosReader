# EPUB 2 & 3.3 Compatibility Support Matrix

- **Matrix Version:** `2.0`
- **Target Specifications:** EPUB 2.0.1, EPUB 3.3 / Reading Systems 3.3, EPUB Accessibility 1.1
- **Parser Version:** `EpubStreamingParser.PARSER_VERSION = 3`
- **Locator Schema:** `PublicationLocator.CURRENT_SCHEMA_VERSION = 1` (`utf16_code_unit`)
- **Search Index Revision:** `BookSearchIndex.INDEX_REVISION = 4`
- **CI Entry Point:** `./gradlew :app:testDiagnosticUnitTest` (executed on every push/PR in `.github/workflows/build-apk.yml`)
- **Executable Corpus:** `app/src/test/kotlin/com/holos/reader/epub/EpubCompatibilityCorpusTest.kt` (alongside `EpubPackageResolutionAndDamagedBookTest.kt`, `MissingXhtmlChapterTest.kt`, `EpubFidelityFixturesTest.kt`, `EpubImagesSvgGalleryFidelityTest.kt`, `EpubLandmarksPageListNavigationTest.kt`, `EpubParserIssuesTest.kt`, `EpubParserNavigationTest.kt`, and `PublicationLocatorTest.kt`)

## Status Legend

Rendering / Navigation, Narration (TTS), and Accessibility are tracked **separately** because a construct can be visually rendered without being spoken (e.g., images, horizontal rules, inline footnotes excluded from default TTS queues) or partially supported in one pipeline only.

| Status | Meaning |
| --- | --- |
| `supported` | Implemented and verified by deterministic synthetic fixtures in CI. |
| `partial` | Core subset works; known limitations or spec-edge gaps are reproduced by a stable fixture ID in CI. |
| `unsupported` | Not implemented or intentionally stripped/ignored; deterministic non-crashing behavior is verified by a stable fixture ID in CI. |
| `untested` | Not yet covered by an automated fixture in the corpus. |

## Feature Matrix

Every row below has a stable Fixture ID (`FIX-01`–`FIX-22`) enforced by `EpubCompatibilityCorpusTest.matrixDocReferencesEveryCorpusFixtureIdWithExactStatusesAndNoNaRows`.

| Fixture ID | Area | Feature / Scenario | Rendering | Narration | Accessibility | Notes / Known Limits |
| --- | --- | --- | --- | --- | --- | --- |
| `FIX-01` | OCF / OPF 2.0 | `META-INF/container.xml`, EPUB 2.0 metadata, `<meta name="cover">`, percent-encoded & Unicode ZIP paths | `supported` | `supported` | `supported` | Resolves relative OPF directories, UTF-8 / percent-encoded paths, and EPUB 2 cover meta. |
| `FIX-02` | OPF 3.3 | EPUB 3.3 package metadata, `properties="cover-image"` & `properties="nav"`, linear vs `linear="no"` spine order | `supported` | `supported` | `supported` | Preserves spine order and `linear` flag; non-linear items stay reachable via explicit TOC links. |
| `FIX-03` | Navigation (EPUB 2) | `toc.ncx` nested `navMap`, fragment targets, and spine fallback when NCX/nav are absent | `supported` | `supported` | `supported` | Nested `navPoint` depth and `#fragment` preserved; falls back to generated spine TOC when missing. |
| `FIX-04` | Navigation (EPUB 3) | `<nav epub:type="toc">`, `page-list`, and `landmarks` with nested `<ol>` and fragments | `supported` | `supported` | `supported` | Parses `toc`, `page-list`, and `landmarks` in a single pass; maps targets to spine indices. |
| `FIX-05` | XHTML & Reading Order | `h1`–`h6`, inter-element prose, inline spans (`b`/`i`/`u`/`s`/`code`/`sup`/`sub`), blockquotes, lists, tables, `<hr>`, `<figure>`/`<figcaption>` | `supported` | `supported` | `supported` | `NarrationPlan` excludes `HR`, `IMAGE`, and decorative `* * *` scene breaks while preserving reading order and heading semantics. |
| `FIX-06` | Footnotes & Notes | `epub:type="noteref"`, `<aside epub:type="footnote">`, backlinks, cross-document endnotes, broken-fragment handling | `partial` | `partial` | `partial` | Same-document `noteref` links resolve with backlink return (`↩`), and `PublisherNoteExtractor.filterSpeakableBlocks` excludes inline footnotes from mixed-chapter TTS queues while keeping dedicated notes chapters speakable. Cross-document endnote preview (`href="notes.xhtml#en1"`) does not resolve in the single-document targets map and remains `partial`. |
| `FIX-07` | Images & SVG | `<img>` with `alt` and empty `alt=""`, inline image ordering, SVG `<image xlink:href>` / `<image href>`, bounded raster sizing, missing assets | `partial` | `unsupported` | `partial` | Raster images (`PNG`/`JPEG`/`WebP`/`GIF`) and SVG `<image>` wrapper references resolve with `alt` preserved for TalkBack and bounded 4 MP decode; inline vector `<path>`-only `<svg>` elements emit no blocks; images are excluded from TTS (`isSpeakable == false`). |
| `FIX-08` | Malformed / Recovery | Missing `container.xml`/OPF, missing spine entry, empty chapter `<body>`, unclosed tags, malformed `%ZZ` escapes | `supported` | `supported` | `supported` | Missing container/OPF fail fast with `IllegalArgumentException`; missing spine XHTML reports `ParsedChapter.missingResource=true` (distinct from valid empty chapter `missingResource=false`), preserves reader position, and recovers unclosed tags and `%ZZ` paths. |
| `FIX-09` | Repeated `href` & `occ` | Repeated spine `href` with and without `occ` (`hrefOccurrence`), spine-shift relocation | `supported` | `supported` | `supported` | `PublicationLocatorResolver` disambiguates repeated `href` entries by `occ`; legacy JSON omitting `"occ"` defaults to `0`. |
| `FIX-10` | Locators & Offsets | UTF-16 surrogate pairs & combining acute marks (`\u0301`), JSON round-trip, anchor/quote relocation, ambiguous match detection | `supported` | `supported` | `supported` | `clampToSafeUtf16Boundary` prevents splitting surrogates or combining marks; ambiguous multi-hit relocations return `LocatorResolution.Ambiguous`. |
| `FIX-11` | Search & Reading Order | `BookSearchNormalizer` case/apostrophe/stress-mark normalization and exact UTF-16 raw offset mapping across blocks | `supported` | `supported` | `supported` | Preserves Ukrainian letter distinctions (`ґ`/`г`, `і`/`и`, `ї`/`і`, `є`/`е`) and maps matches back to exact raw UTF-16 ranges. |
| `FIX-12` | Stripped / Unsupported | `<style>` CSS rules, `<script>`, `<math>` MathML, standalone `.svg` spine documents, `META-INF/encryption.xml` DRM | `unsupported` | `unsupported` | `unsupported` | `<style>` and `<script>` are stripped; `<math>` flattens raw inline text without MathML formatting/speech semantics; DRM/encrypted resources are not decrypted (reported in `PackageDiagnostics.drmProtectedEntries`); standalone `.svg` spine items emit a single non-spoken `BlockType.IMAGE` block. |
| `FIX-13` | Multi-Rootfile & Fallbacks | Multiple `<rootfile>` entries in `container.xml` (ignoring comments & non-OPF entries), manifest `fallback` chains, cyclic/missing fallback guards | `supported` | `supported` | `supported` | Selects first existing `application/oebps-package+xml` rendition while recording all rootfiles; resolves unsupported spine items along `fallback` chains to XHTML/HTML and terminates cyclic/missing fallbacks safely (`EpubPackageResolutionAndDamagedBookTest`). |
| `FIX-14` | Package Metadata & DRM Diagnosis | EPUB 3 `refines` (`title-type="main"`, `role`), alternate titles, `dc:identifier`/`unique-identifier`, multiple BCP 47 languages, `belongs-to-collection`/series, `encryption.xml` DRM vs font obfuscation | `supported` | `supported` | `supported` | Preserves primary + alternate titles, contributors/roles, identifiers, languages, series/collections, and separates IDPF/Adobe font obfuscation from DRM-protected entries. |
| `FIX-15` | Structured Lists & Tables | Nested `<ol start>`/`<li value>`/`reversed`, `<ul>` depth, table `<caption>` and `<th>` header rows | `supported` | `supported` | `supported` | Preserves ordered numbering, `listDepth` visual indentation, table `<caption>` as `BlockType.CAPTION`, and `isTableHeader` semantics. |
| `FIX-16` | Language & Bidi (`#200`, `#223`) | `<html>`/`<body>`/block/inline `xml:lang` & `lang`, `dir` (`ltr`/`rtl`/`auto`), mixed Ukrainian/RTL/Latin/numeric UTF-16 offsets, cross-chapter TTS routing | `partial` | `partial` | `partial` | `ReaderBlock` carries inherited `lang`/`dir` and inline `langSpans`; `ReaderActivity` applies `View.TEXT_DIRECTION_RTL`/`LTR`; `SupertonicLanguageSplitter.splitWithMarkup` routes explicit markup across chapter boundaries for Supertonic's supported languages with safe fallback to `uk` for unsupported engine languages (e.g., `he`). Holos ONNX remains `uk`-only. |
| `FIX-17` | Vertical / Ruby / CJK (`#185`, `#200`) | CSS `writing-mode: vertical-rl`, `<ruby>`/`<rt>` annotations, CJK vertical punctuation | `unsupported` | `unsupported` | `unsupported` | Native vertical scrolling `ListView` only; `writing-mode` CSS is stripped and `<ruby>`/`<rt>` flattens inline without ruby positioning or phonetic speech suppression. |
| `FIX-18` | CSS & Embedded Fonts (`#185`) | Embedded font discovery (`resolveBookTypeface`), linked CSS, `<style>` cascade, relative units, `<pre>` whitespace, hyphenation | `partial` | `unsupported` | `partial` | Basic embedded TTF/OTF discovery exists in `EpubSession.resolveBookTypeface`; `<style>` is stripped, full CSS cascade/author-vs-user precedence/CSS hyphenation are unsupported; styling is not reflected in TTS. |
| `FIX-19` | Paginated Layout (`#204`) | Optional paginated reading mode, adaptive tablet spreads, RTL spine `page-progression-direction` | `unsupported` | `unsupported` | `unsupported` | Scrolling block reader only (`ListView`); `page-list` print-page metadata parses cleanly, but viewport-recomputed pagination, spreads, and RTL horizontal page turns are not implemented. |
| `FIX-20` | Fixed Layout (`#211`) | `rendition:layout=pre-paginated`, `rendition:spread`, `<meta name="viewport">`, positioned fixed spreads with pinch-zoom | `unsupported` | `unsupported` | `unsupported` | Reflowable block reader only; pre-paginated EPUBs open deterministically as reflowable text fallback without fixed coordinate positioning or spread zoom. |
| `FIX-21` | Media & SMIL (`#207`) | EPUB Media Overlays (`.smil`), embedded `<audio>` / `<video>` | `unsupported` | `unsupported` | `unsupported` | Publisher SMIL media overlays are ignored; native TTS `NarrationPlan` drives spoken blocks instead of synchronized publisher audio clips. |
| `FIX-22` | Accessibility Metadata (`#209`) | EPUB Accessibility 1.1 `schema:accessMode`, `schema:accessModeSufficient`, `schema:accessibilityFeature`, `schema:accessibilityHazard`, `schema:accessibilitySummary`, `dcterms:conformsTo`, `a11y:certifiedBy` | `supported` | `supported` | `supported` | Parsed by `EpubStreamingParser.parsePackage` into `PublicationAccessibilityMetadata` and surfaced in accessible metadata rows via `ReaderAccessibilitySemantics`. |

## Fixture Classification & Validation Policy

### 1. Well-Formed EPUB 2.0.1 & EPUB 3.3 Fixtures

- **Well-Formed EPUB 2.0.1:** `FIX-01`, `FIX-03`
- **Well-Formed EPUB 3.3:** `FIX-02`, `FIX-04`, `FIX-05`, `FIX-06`, `FIX-07`, `FIX-09`, `FIX-13`, `FIX-14`, `FIX-15`, `FIX-16`, `FIX-17`, `FIX-18`, `FIX-19`, `FIX-20`, `FIX-21`, `FIX-22`
- **Component / Pure-Logic Fixtures:** `FIX-10` (UTF-16 locator offsets/clamping), `FIX-11` (`BookSearchNormalizer`)

Every well-formed synthetic EPUB above is validated on every CI run by `StrictEpubValidator.validateWellFormed` inside `EpubCompatibilityCorpusTest.kt`:
- Verifies OCF `mimetype` is the first ZIP entry, `ZipEntry.STORED` (uncompressed), zero extra bytes, exact ASCII `application/epub+zip`.
- Verifies `META-INF/container.xml` parses as strict namespace-aware XML (`urn:oasis:names:tc:opendocument:xmlns:container`) referencing an existing `application/oebps-package+xml` rootfile.
- Verifies the OPF package parses as strict XML (`http://www.idpf.org/2007/opf`), declares `version` `2.0`/`3.0`/`3.3` and non-empty `dc:title`, has unique manifest IDs with every local percent-decoded `href` present in the archive, valid spine `idref` targets, an EPUB 3 `properties="nav"` XHTML document, and strict XML well-formedness on every XHTML spine item.

**External EPUBCheck availability:** `epubcheck` is **not** preinstalled on HomePC or the standard `ubuntu-latest` GitHub Actions runner used by `.github/workflows/build-apk.yml`. `StrictEpubValidator` therefore serves as the deterministic, zero-network CI conformance gate, and developers with EPUBCheck 5.x installed locally can additionally run `java -jar epubcheck.jar <fixture.epub>` against any exported synthetic fixture.

### 2. Intentionally Damaged / Negative Fixtures (Recorded Separately)

- **`FIX-08` (Malformed / Recovery):** Missing `META-INF/container.xml` (fail-fast `IllegalArgumentException`), missing OPF rootfile (fail-fast `IllegalArgumentException`), missing spine XHTML (`missingResource=true` vs valid empty chapter `missingResource=false`), unclosed HTML tags, and malformed `%ZZ` percent-escapes.
- **`FIX-12` (Protected / Stripped / Unsupported):** AES-128-CBC DRM entry in `META-INF/encryption.xml` (reported in `PackageDiagnostics.drmProtectedEntries`, never decrypted), `<style>`/`<script>` stripping, `<math>` flattening, and standalone `.svg` spine item handling.
- **Additional damaged-package edge cases** (cyclic and missing manifest `fallback` chains, XML comments containing decoy `<rootfile>` tags, repeated manifest/spine targets) are verified in `EpubPackageResolutionAndDamagedBookTest.kt`.

## Running the Corpus Locally

```bash
./gradlew :app:testDiagnosticUnitTest --tests "com.holos.reader.epub.EpubCompatibilityCorpusTest"
```
