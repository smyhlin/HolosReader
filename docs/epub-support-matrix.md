# EPUB 2 & 3.3 Compatibility Support Matrix

- **Matrix Version:** `1.0`
- **Target Specifications:** EPUB 2.0.1, EPUB 3.3 / Reading Systems 3.3
- **Parser Version:** `EpubStreamingParser.PARSER_VERSION = 3`
- **Locator Schema:** `PublicationLocator.CURRENT_SCHEMA_VERSION = 1` (`utf16_code_unit`)
- **Search Index Revision:** `BookSearchIndex.INDEX_REVISION = 4`
- **Executable Corpus:** `app/src/test/kotlin/com/holos/reader/epub/EpubCompatibilityCorpusTest.kt` (alongside `EpubPackageResolutionAndDamagedBookTest.kt`, `MissingXhtmlChapterTest.kt`, `EpubFidelityFixturesTest.kt`, `EpubParserIssuesTest.kt`, `EpubParserNavigationTest.kt`, and `PublicationLocatorTest.kt`)

## Status Legend

Rendering / Navigation and Narration (TTS) are tracked **separately** because a construct can be visually rendered without being spoken (e.g., images, horizontal rules, inline footnotes excluded from default TTS queues) or partially supported in one pipeline only.

| Status | Meaning |
| --- | --- |
| `supported` | Implemented and verified by deterministic synthetic fixtures in CI. |
| `partial` | Core subset works; known limitations or spec-edge gaps are reproduced and documented below. |
| `unsupported` | Not implemented or intentionally stripped/ignored by the streaming parser or renderer. |
| `untested` | Not yet covered by an automated fixture in the corpus. |

## Feature Matrix

| Fixture ID | Area | Feature / Scenario | Rendering | Narration | Notes / Known Limits |
| --- | --- | --- | --- | --- | --- |
| `FIX-01` | OCF / OPF 2.0 | `META-INF/container.xml`, EPUB 2.0 metadata, `<meta name="cover">`, percent-encoded & Unicode ZIP paths | `supported` | `supported` | Resolves relative OPF directories, UTF-8 / percent-encoded paths, and EPUB 2 cover meta. |
| `FIX-02` | OPF 3.3 | EPUB 3.3 package metadata, `properties="cover-image"` & `properties="nav"`, linear vs `linear="no"` spine order | `supported` | `supported` | Preserves spine order and `linear` flag; non-linear items stay reachable via explicit TOC links. |
| `FIX-03` | Navigation (EPUB 2) | `toc.ncx` nested `navMap`, fragment targets, and spine fallback when NCX/nav are absent | `supported` | `supported` | Nested `navPoint` depth and `#fragment` preserved; falls back to generated spine TOC when missing. |
| `FIX-04` | Navigation (EPUB 3) | `<nav epub:type="toc">`, `page-list`, and `landmarks` with nested `<ol>` and fragments | `supported` | `supported` | Parses `toc`, `page-list`, and `landmarks` in a single pass; maps targets to spine indices. |
| `FIX-05` | XHTML & Reading Order | `h1`–`h6`, inter-element prose, inline spans (`b`/`i`/`u`/`s`/`code`/`sup`/`sub`), blockquotes, lists, tables, `<hr>`, `<figure>`/`<figcaption>` | `supported` | `supported` | `NarrationPlan` excludes `HR`, `IMAGE`, and decorative `* * *` scene breaks while preserving reading order. |
| `FIX-06` | Footnotes & Notes | `epub:type="noteref"`, `<aside epub:type="footnote">`, backlinks, broken-fragment handling | `partial` | `partial` | Inline footnotes render visually and are filtered from default TTS queue via `PublisherNoteExtractor.filterSpeakableBlocks`; cross-document endnotes and popup UI are partial. |
| `FIX-07` | Images & SVG | `<img>` with `alt` and empty `alt=""`, inline image ordering, SVG `<image xlink:href>` / `<image href>`, bounded raster sizing, missing assets | `partial` | `unsupported` | Raster images (`PNG`/`JPEG`/`WebP`/`GIF`) and SVG `<image>` wrapper references resolve; raw vector `<svg>` path drawing and image maps are unsupported; images are not spoken in TTS. |
| `FIX-08` | Malformed / Recovery | Missing `container.xml`/OPF, missing spine entry, empty chapter `<body>`, unclosed tags, malformed `%ZZ` escapes | `supported` | `supported` | Missing container/OPF fail fast with `IllegalArgumentException`; missing spine XHTML reports `ParsedChapter.missingResource=true` (distinct from valid empty chapter `missingResource=false`), preserves reader position, and marks search index incomplete. |
| `FIX-09` | Repeated `href` & `occ` | Repeated spine `href` with and without `occ` (`hrefOccurrence`), spine-shift relocation | `supported` | `supported` | `PublicationLocatorResolver` disambiguates repeated `href` entries by `occ`; legacy JSON omitting `"occ"` defaults to `0`. |
| `FIX-10` | Locators & Offsets | UTF-16 surrogate pairs & combining acute marks (`\u0301`), JSON round-trip, anchor/quote relocation, ambiguous match detection | `supported` | `supported` | `clampToSafeUtf16Boundary` prevents splitting surrogates or combining marks; ambiguous multi-hit relocations return `LocatorResolution.Ambiguous`. |
| `FIX-11` | Search & Reading Order | `BookSearchNormalizer` case/apostrophe/stress-mark normalization and exact UTF-16 raw offset mapping across blocks | `supported` | `supported` | Preserves Ukrainian letter distinctions (`ґ`/`г`, `і`/`и`, `ї`/`і`, `є`/`е`) and maps matches back to exact raw UTF-16 ranges. |
| `FIX-12` | Stripped / Unsupported | `<style>` CSS rules, `<script>`, `<math>` MathML, standalone `.svg` spine documents, `META-INF/encryption.xml` DRM | `unsupported` | `unsupported` | `<style>` and `<script>` are stripped; `<math>` flattens raw inline text without MathML formatting/speech semantics; DRM/encrypted resources are not decrypted (reported in `PackageDiagnostics.drmProtectedEntries`, distinct from IDPF/Adobe font obfuscation); standalone vector-only `.svg` chapters produce no raster/text blocks. |
| `FIX-13` | Multi-Rootfile & Fallbacks | Multiple `<rootfile>` entries in `container.xml` (ignoring comments & non-OPF entries), manifest `fallback` chains, cyclic/missing fallback guards | `supported` | `supported` | Selects first existing `application/oebps-package+xml` rendition while recording all rootfiles; resolves unsupported spine items along `fallback` chains to XHTML/HTML and terminates cyclic or missing fallbacks safely in `PackageDiagnostics` (`EpubPackageResolutionAndDamagedBookTest`). |
| `FIX-14` | Package Metadata & DRM Diagnosis | EPUB 3 `refines` (`title-type="main"`, `role`), alternate titles, `dc:identifier`/`unique-identifier`, multiple BCP 47 languages, `belongs-to-collection`, `encryption.xml` DRM vs font obfuscation | `supported` | `supported` | Preserves primary + alternate titles, contributors/roles, identifiers, languages, collections, and separates DRM-protected entries from font obfuscation without breaking existing book IDs (`EpubPackageResolutionAndDamagedBookTest`). |
| `N/A` | CSS & Embedded Fonts | Embedded font discovery (`resolveBookTypeface`) and CSS font-family hints | `partial` | `unsupported` | Basic embedded TTF/OTF discovery exists in `EpubSession`; full CSS cascade, floats, columns, and custom layout properties are unsupported. |
| `N/A` | Fixed Layout | `rendition:layout=pre-paginated`, `rendition:spread`, viewport sizing | `unsupported` | `unsupported` | Reflowable block reader only; fixed-layout positioning is not implemented. |
| `N/A` | Media & SMIL | EPUB Media Overlays (`.smil`), embedded `<audio>` / `<video>` | `unsupported` | `unsupported` | Native TTS narration is used instead of publisher SMIL audio overlays. |
| `N/A` | Accessibility Metadata | OPF `schema:accessMode`, `schema:accessibilityFeature`, `schema:accessibilityHazard` declarations | `untested` | `untested` | Tracked under #209; publisher accessibility metadata surfacing is not yet implemented. |

## Reproducing Documented `partial` and `unsupported` Cases

Run the deterministic compatibility corpus on the JVM without an emulator or network access:

```bash
./gradlew :app:testDiagnosticUnitTest --tests "com.holos.reader.epub.EpubCompatibilityCorpusTest"
```

Key reproduced limitations:
1. **`FIX-06` (Partial):** `PublisherNoteExtractor` resolves same-document `<aside epub:type="footnote">` targets and excludes inline footnotes from mixed-chapter TTS queues while keeping dedicated notes-only chapters speakable; broken `#missing` fragments safely resolve to `null`.
2. **`FIX-07` (Partial rendering / Unsupported narration):** `<svg><image xlink:href="..."/></svg>` and `<image href="..."/>` emit `BlockType.IMAGE` blocks with `isSpeakable == false`, while inline vector `<path>`-only `<svg>` elements emit no blocks.
3. **`FIX-12` (Unsupported):** `<style>` and `<script>` subtrees are stripped; `<math>` flattens raw inline text without MathML layout or math narration; standalone vector-only `.svg` spine documents emit no blocks; `META-INF/encryption.xml` is not decrypted.
