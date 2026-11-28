# HolosReader follow-up and issue acceptance

This document tracks the Android polish candidate and the evidence still needed for its issue-specific acceptance. The 2026-11-28 inventory started with issues #131–#142. The polish pass added #143–#149 for catalog/import acceptance, remaining playback qualification, and planned content intake. Keep issues open until their actual acceptance gates pass; a successful build or a smaller issue count does not establish completion.

The earlier published audit baseline was `ed079b1229baa59027718345aa6ca5f2377b2fa1`. Its installation on a phone does not verify the current candidate or complete the individual device checks below.

## Verified evidence and remaining verification

| Gate | Current evidence |
| --- | --- |
| JVM regression suites | **223 Debug and 226 Diagnostic tests passed** in the integrated candidate. |
| Android builds | Debug/Diagnostic lint and APK assembly passed. The R8 release build passed; this is build evidence, not a published release. |
| Diagnostic isolation | The APK checker found the diagnostic logger in Diagnostic and confirmed its absence from Debug and Release. |
| Real Android SQLite/import instrumentation | **Eight tests passed on the API 30 emulator**, including the fresh-install and version-6-to-7 content-hash index migration, query-plan use, and preservation of existing books/progress/bookmarks. The runner uses isolated synthetic books and databases. |
| Library interaction on API 30, 360 dp | Pasted-text creation/opening, search restoration after rotation, selection and checked-state restoration after rotation, and Back exiting selection were exercised successfully. |
| Large text | At 200% system text on the 360 dp API 30 emulator, the library toolbar reflows and the filtered-empty action remains reachable without a floating-player overlap. Settings rows stack and named 48 dp steppers remain reachable. Full TalkBack listening and every menu combination remain device acceptance work. |
| Physical-device acceptance | Current-candidate TTS listening, accelerator execution and real catalog/server journeys remain the gates stated below. Emulator and JVM results do not establish those outcomes. |

## Existing issues

| Issue | Implementation state | Remaining acceptance checkpoint |
| --- | --- | --- |
| [#131](https://github.com/smyhlin/HolosReader/issues/131) Download completion | Retained transfer state and one-time completion events are separated. Status is bound to an individual attempt. | Successful foreground/background completion appears once; installed controls refresh with notifications disabled; rotation and successive transfers do not replay completion or display another transfer in an old dialog. Check failure/retry too. |
| [#132](https://github.com/smyhlin/HolosReader/issues/132) Contextual Stress menu | Shared icon menu distinguishes download/import actions, precision, size and recommendation. | Exercise FP16, INT8, local import and Cancel in English/Ukrainian; check large text and TalkBack. |
| [#133](https://github.com/smyhlin/HolosReader/issues/133) Picker chevron | Separate drawable replaces the typeface-dependent text arrow. | Inspect long labels, large fonts, custom typefaces and concurrency values. |
| [#134](https://github.com/smyhlin/HolosReader/issues/134) Preferred Font | Typeface samples and selected-state presentation are implemented. | Verify visible sample differences, effective selection, persistence and EPUB font override behavior. |
| [#135](https://github.com/smyhlin/HolosReader/issues/135) Orientation | Illustrated choices and selected state are implemented. | Verify actual Auto, Portrait and Landscape behavior and persistence. |
| [#136](https://github.com/smyhlin/HolosReader/issues/136) App Language | System/Ukrainian/English choices retain text labels and decorative visual cues. | Verify application/persistence, TalkBack announcements and both localized layouts. |
| [#137](https://github.com/smyhlin/HolosReader/issues/137) Chapter Pull Animation | Illustrated options retain their existing preference keys. | Select each option, exercise the actual chapter-edge gesture and reopen settings. |
| [#138](https://github.com/smyhlin/HolosReader/issues/138) Download queue | FIFO deduplication, per-row state, active/queued cancellation, opaque attempt IDs and cancellation/publication arbitration are implemented. Network writers retain ownership until they stop; partial transfers support verified retry. | Run three transfers with active and queued cancellation, immediate retry and rapid duplicate taps. Check background service/notification behavior, large text, TalkBack and installed state. The waiting list remains in memory and is lost on force-stop. Verify intended model selection is preserved. |
| [#139](https://github.com/smyhlin/HolosReader/issues/139) Scrubber preview | Preview and commit paths are separated. **Back cancels an unfinished preview and dismisses the overlay; Undo reverses committed navigation.** This is the acceptance decision. | Drag across chapters, reverse quickly, cancel and release during playing/paused states. Verify no stale paints or preview progress writes, one commit on release, correct Back behavior and separate Undo restoration. |
| [#140](https://github.com/smyhlin/HolosReader/issues/140) Letter ranks | Context-sensitive A/B/F/FF/S/SS normalization and exclusion coverage are implemented. | Listen for the agreed Ukrainian names and natural pacing beside ordinary text and Roman numerals; source EPUB text must remain unchanged. |
| [#141](https://github.com/smyhlin/HolosReader/issues/141) LiteRT and QNN | Both choices are visible with an honest explanation that this build lacks the backends. NNAPI labels no longer assert proven GPU/NPU execution. **Actual LiteRT/QNN adapters are absent.** | Implement and qualify both paths on compatible Android hardware, including pinned model packages, atomic activation/rollback, actual execution evidence, per-add-on compatibility and accessible capability/error states. Keep Auto unchanged. |
| [#142](https://github.com/smyhlin/HolosReader/issues/142) Remote TTS and Save Audio | Android scope is specified; the remote client and server-backed rendering flow remain unimplemented. A versioned API and test server are separate-project dependencies. | Verify endpoint/consent/authentication, trusted HTTPS, ordered streaming, stop/seek cancellation, reconnect, render-job progress, validated cache publication and offline seek/highlighting with no server requests or local synthesis. Server hosting and Linux/Windows deployment are outside this repository's acceptance. |

## Implementation and verification lanes

### Library imports and state

The candidate retains import work across activity recreation, keeps cancellation separate from import failure, cleans abandoned staging files and serializes content-identity publication. Schema 7 gives fresh and upgraded databases the content-hash index used by deduplication. Reimport/relink retains the existing book ID, progress and bookmarks. Search and selection state survive rotation; Back exits selection.

The eight SQLite tests and targeted 200% library/settings layout checks passed. Exercise document-provider folder/multi-select imports with mixed valid, duplicate, detached and malformed EPUBs, cancellation, provider errors and activity recreation. Verify counts reflect actual outcomes and cancellation never presents a failure or success for work that did not complete.

### OPDS 1.x and OPDS 2

**Both formats are implemented**, with **19 parser/transport tests**. Library → Add Book → OPDS catalogs supports user-supplied HTTPS catalogs, navigation, metadata, pagination, supported search templates and direct EPUB acquisition into the existing importer. OPDS 2 adds JSON navigation/publications/groups and acquisition handling while retaining OPDS 1.x regression coverage. Private catalog credentials remain scoped to the browse session and origin.

The remaining device gate is a real public HTTPS catalog and a private HTTPS catalog, including Calibre-style search/authentication where supported. Check discovery/negotiation, pagination, cancellation, retry, malformed feeds, invalid TLS, credential isolation and byte-identical reacquisition. Saved roots remain query-free. Do not imply support for DRM, purchases, every authentication system or every catalog dialect. [OPDS 1.2](https://specs.opds.io/opds-1.2) · [OPDS 2.0](https://specs.opds.io/opds-2.0) · [Calibre authentication configuration](https://manual.calibre-ebook.com/generated/en/calibre-server.html)

### Playback continuity

Residual FlashSR stalls, FlashSR-off starvation and Supertonic Emotion Pacing need separate matched device comparisons. Keep the passage, model/voice, speed, add-ons, route and thread count fixed. Exercise Holos, Supertonic and supported mixed adaptive roles independently. Voice previews must pause the book without mixing; only a deliberate Play resumes it.

Use Diagnostic to correlate audible gaps with first PCM, producer stage time, queue PCM, consumer-pending PCM, AudioTrack frames/head/underruns/refills and memory observations. Separately sampled buffers provide an estimate, not an exact acoustic silence measurement. Whole-process PSS and native heap allocations measure different things; temperature correlation alone does not establish causation. Preserve seek/cancellation, paragraph order and offline recipe correctness when making performance changes. The current emulator checks provide no new phone TTS timing evidence.

### #141 runtime adapters and compatible packages

Host LiteRT CPU/XNNPACK execution and compile/DEX experiments do not prove Android delegate execution. Implement LiteRT and QNN against compatible pinned artifacts, verify actual graph placement, and publish a device/model/provider matrix. Stage and validate packages before atomic activation; retain a working configuration on cancellation, corruption or initialization failure. Qualify Contextual Stress, Emotion Pacing, FlashSR, adaptive roles and voice encoding independently.

Distinguish confirmed unsupported hardware, unverified support, missing compatible packages, runtime failure and an adapter unavailable in this build. Keep unavailable choices visible with localized, accessible explanations. Use “Not supported on this device” / “Не підтримується на цьому пристрої” only for confirmed device incompatibility. Preserve Auto's NNAPI → XNNPACK → CPU chain and reading position; never label CPU fallback as GPU/HTP. [Accelerator evidence and qualification](ANDROID_ACCELERATOR_EVALUATION.md).

### Web articles, web-novel chapters and feed subscriptions

These are planned follow-ups, not implemented features of this candidate. URL import should retrieve bounded user-selected content, show a review before import, preserve supported chapter order and deduplicate confirmed imports. Track RSS, Atom and JSON Feed subscriptions separately, with explicit refresh, new/seen-entry, deduplication and removal behavior. Track URL intake in [#148](https://github.com/smyhlin/HolosReader/issues/148) and subscriptions in [#149](https://github.com/smyhlin/HolosReader/issues/149); do not promise universal site support.

### #142 Android remote client

Use the separate server project's versioned capabilities, authentication, stream framing, render-job and cancellation contract. The Android client needs a user-entered domain/IP endpoint, explicit disclosure of where book text goes, a connection test, trusted HTTPS and origin-safe redirects. Keep app-wide cleartext blocking.

Live playback must reject stale/out-of-order chunks and preserve position on stop, seek and disconnect. Save Audio must submit a job, expose progress/cancel/retry, validate the downloaded audio/index/manifest and atomically publish it into the existing leased cache with original block IDs and offsets. Valid downloaded chapters must seek and highlight offline without contacting the server or bootstrapping local synthesis. Real-phone acceptance follows API availability; server containers, hosting and Linux/Windows deployment belong to the server project.

## Follow-up tracker

| Issue | State after this implementation pass |
| --- | --- |
| [#143 OPDS catalogs](https://github.com/smyhlin/HolosReader/issues/143) | OPDS 1/2 implementation and parser/transport regression coverage present; public/private live catalog acceptance remains. |
| [#145 Library import lifecycle/storage](https://github.com/smyhlin/HolosReader/issues/145) | Retained session, cancellation, atomic cleanup, schema-7 index, and eight Android storage regressions implemented; document-provider lifecycle cases remain. |
| [#144 FlashSR-on stalls](https://github.com/smyhlin/HolosReader/issues/144) | Prior reported handset symptom; requires a fresh matched device investigation and actual listening acceptance. |
| [#146 FlashSR-off starvation](https://github.com/smyhlin/HolosReader/issues/146) | Prior reported handset symptom; cause remains unproven. |
| [#147 Supertonic Pacing](https://github.com/smyhlin/HolosReader/issues/147) | Existing lookahead needs matched paragraph-boundary qualification; not a newly proven regression. |
| [#148 Web URL import](https://github.com/smyhlin/HolosReader/issues/148) | Planned, not implemented. |
| [#149 Feed subscriptions](https://github.com/smyhlin/HolosReader/issues/149) | Planned, not implemented. |

### Reproduce the local gates

With JDK 17 and Android SDK 35 configured, run:

```sh
./gradlew :app:testDebugUnitTest :app:testDiagnosticUnitTest :app:lintDebug :app:lintDiagnostic :app:assembleDebug :app:assembleDiagnostic :app:assembleDiagnosticAndroidTest :app:assembleRelease
python3 -m unittest discover -s tools/tests -v
python3 tools/verify_diagnostic_apks.py app/build/outputs/apk/diagnostic/app-diagnostic.apk app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/release/app-release.apk
```

For the framework-only Android tests, install the Diagnostic and Diagnostic AndroidTest APKs on an explicit emulator target and run `am instrument -w -r com.holos.reader.diagnostic.test/com.holos.reader.test.RegressionInstrumentation`. The runner refuses the normal app and isolates its synthetic files/database. The three provider-profile Python tests also pass. Local release assembly is an R8/build check, not authorization or evidence of production signing or publication.
