# HolosReader follow-up and issue acceptance

This document tracks [PR #150](https://github.com/smyhlin/HolosReader/pull/150), on `codex/holosreader-polish-20261128`, and the evidence still needed for its issue-specific acceptance. The 2026-11-28 inventory started with issues #131–#142. The polish pass added #143–#149 for catalog/import acceptance, remaining playback qualification, and planned content intake. Keep issues open until their actual acceptance gates pass; a successful build or a smaller issue count does not establish completion.

The earlier published audit baseline was `ed079b1229baa59027718345aa6ca5f2377b2fa1`. Its installation on a phone does not verify the current candidate or complete the individual device checks below.

## Verified evidence and remaining verification

The final production-source change is `8eb8fde`; subsequent commits update evidence only. The full local build/test gates below passed again after that change.

| Gate | Current evidence |
| --- | --- |
| JVM regression suites | **227 Debug and 230 Diagnostic tests passed** in the integrated candidate. |
| Android builds | Debug/Diagnostic lint and Debug, Diagnostic and Diagnostic AndroidTest APK assembly passed. Release assembly with R8 passed; this is build evidence, not a published release. |
| Diagnostic isolation | The APK checker found the diagnostic logger in Diagnostic and confirmed its absence from Debug and Release. |
| Android instrumentation | **All 10 cases passed on the API 30 emulator:** eight SQLite/import cases, including fresh/schema-6-to-7 hash-index query-plan and data-preservation checks; and two OPDS cases covering cold parser initialization/search templates and delivery of background failures to the main-thread callback. Test files/databases are isolated. |
| Library interaction on API 30, 360 dp | Pasted-text creation/opening, search restoration after rotation, selection and checked-state restoration after rotation, and Back exiting selection were exercised successfully. |
| Large text | At 200% system text on the 360 dp API 30 emulator, the library toolbar reflows and the filtered-empty action remains reachable without a floating-player overlap. Settings rows stack and named 48 dp steppers remain reachable. Full TalkBack listening and every menu combination remain device acceptance work. |
| Live public OPDS 2 journey | API 30, 360 dp: the public test catalog opened, French publications and Voyage details loaded, and Add EPUB succeeded. Reacquisition retained the same two-book library and database identity/progress. Back history and the remembered root worked. |
| Reader navigation and labels | The paused-reader jump → Undo → Redo journey returned to the expected pages. Back dismissed the overlay while retaining the committed position. The English cover fallback displayed “Chapter 1 / 50” in the header and player; authored French “Chapitre 1” stayed unchanged in the TOC, header and player. |
| Offline imported EPUB | After force-stop/restart with Wi-Fi/mobile data disabled and Android reporting no active default network, the imported book opened and French chapter text was readable through the TOC. |
| Physical-device acceptance | Current-candidate phone TTS listening, accelerator execution, production/private catalog coverage and remote-server journeys remain the gates below. Public test-catalog evidence is from the emulator. |

## Existing issues

| Issue | Implementation state | Remaining acceptance checkpoint |
| --- | --- | --- |
| [#131](https://github.com/smyhlin/HolosReader/issues/131) Download completion | Retained transfer state and one-time completion events are separated. Status is bound to an individual attempt. | Successful foreground/background completion appears once; installed controls refresh with notifications disabled; rotation and successive transfers do not replay completion or display another transfer in an old dialog. Check failure/retry too. |
| [#132](https://github.com/smyhlin/HolosReader/issues/132) Contextual Stress menu | Shared icon menu distinguishes download/import actions, precision, size and recommendation. | Exercise FP16, INT8, local import and Cancel in English/Ukrainian; check large text and TalkBack. |
| [#133](https://github.com/smyhlin/HolosReader/issues/133) Picker chevron | Separate drawable replaces the typeface-dependent text arrow. | Inspect long labels, large fonts, custom typefaces and concurrency values. |
| [#134](https://github.com/smyhlin/HolosReader/issues/134) Preferred Font | Typeface samples and selected-state presentation are implemented. | Verify visible sample differences, effective selection, persistence and EPUB font override behavior. |
| [#135](https://github.com/smyhlin/HolosReader/issues/135) Orientation | Illustrated choices and selected state are implemented. | Verify actual Auto, Portrait and Landscape behavior and persistence. |
| [#136](https://github.com/smyhlin/HolosReader/issues/136) App Language | System/Ukrainian/English choices retain text labels and decorative visual cues. Missing chapter titles now receive a localized reader fallback; the English cover header/player and unchanged authored French title were verified. | Verify language application/persistence, TalkBack announcements and both localized layouts. Parser-generated TOC titles from books without navigation are persisted without provenance; safely localize those separately without rewriting authored Ukrainian titles. |
| [#137](https://github.com/smyhlin/HolosReader/issues/137) Chapter Pull Animation | Illustrated options retain their existing preference keys. | Select each option, exercise the actual chapter-edge gesture and reopen settings. |
| [#138](https://github.com/smyhlin/HolosReader/issues/138) Download queue | FIFO deduplication, per-row state, active/queued cancellation, opaque attempt IDs and cancellation/publication arbitration are implemented. Network writers retain ownership until they stop; partial transfers support verified retry. | Run three transfers with active and queued cancellation, immediate retry and rapid duplicate taps. Check background service/notification behavior, large text, TalkBack and installed state. The waiting list remains in memory and is lost on force-stop. Verify intended model selection is preserved. |
| [#139](https://github.com/smyhlin/HolosReader/issues/139) Scrubber preview | Preview and commit paths are separated. **Back cancels an unfinished preview and dismisses the overlay; Undo reverses committed navigation.** This is the acceptance decision. | Drag across chapters, reverse quickly, cancel and release during playing/paused states. Verify no stale paints or preview progress writes, one commit on release, correct Back behavior and separate Undo restoration. |
| [#140](https://github.com/smyhlin/HolosReader/issues/140) Letter ranks | Context-sensitive A/B/F/FF/S/SS normalization and exclusion coverage are implemented. | Listen for the agreed Ukrainian names and natural pacing beside ordinary text and Roman numerals; source EPUB text must remain unchanged. |
| [#141](https://github.com/smyhlin/HolosReader/issues/141) LiteRT and QNN | Both choices are visible with an honest explanation that this build lacks the backends. NNAPI labels no longer assert proven GPU/NPU execution. **Actual LiteRT/QNN adapters are absent.** | Implement and qualify both paths on compatible Android hardware, including pinned model packages, atomic activation/rollback, actual execution evidence, per-add-on compatibility and accessible capability/error states. Keep Auto unchanged. |
| [#142](https://github.com/smyhlin/HolosReader/issues/142) Remote TTS and Save Audio | Reader API v1 is available. Speech settings can test and save a trusted HTTPS origin with a separate private token. Opt-in live PCM and server-backed chapter saving use the regular Reader entry points. Android interaction and playback acceptance remain open. | Verify endpoint/consent/authentication, trusted HTTPS, ordered streaming, stop/seek cancellation, reconnect, render-job progress, validated cache publication and offline seek/highlighting with no server requests or local synthesis. Server hosting and Linux/Windows deployment are outside this repository's acceptance. |

## Implementation and verification lanes

### Library imports and state

The candidate retains import work across activity recreation, keeps cancellation separate from import failure, cleans abandoned staging files and serializes content-identity publication. Schema 7 gives fresh and upgraded databases the content-hash index used by deduplication. Reimport/relink retains the existing book ID, progress and bookmarks. Search and selection state survive rotation; Back exits selection.

The eight SQLite tests and targeted 200% library/settings layout checks passed. Exercise document-provider folder/multi-select imports with mixed valid, duplicate, detached and malformed EPUBs, cancellation, provider errors and activity recreation. Verify counts reflect actual outcomes and cancellation never presents a failure or success for work that did not complete.

### OPDS 1.x and OPDS 2

**Both formats are implemented**, with **23 focused parser/transport/task-completion JVM cases** plus two Android OPDS instrumentation cases. Library → Add Book → OPDS catalogs supports user-supplied HTTPS catalogs, navigation, metadata, pagination, supported search templates and direct EPUB acquisition into the existing importer. OPDS 2 adds JSON navigation/publications/groups and acquisition handling while retaining OPDS 1.x regression coverage. Private catalog credentials remain scoped to the browse session and origin.

Live API 30/360 dp testing of [the public OPDS 2 test catalog](https://test.opds.io/2.0/home.json) verified root navigation → French publications → Voyage details → Add EPUB. Reacquiring the same book left the library at two books. Copied pre/post SQLite snapshots confirmed the exact book IDs, content hashes, index row counts, reading positions and added timestamps were preserved. Back returned through catalog history, and the saved root was remembered.

After a force-stop/restart with Wi-Fi and mobile data disabled, Android reported **no active default network**. The imported EPUB still opened, and TOC navigation to French “Chapitre 1” exposed readable chapter text. This verifies local EPUB availability; it does not establish offline remote-TTS audio support.

Live QA initially exposed a spinner caused by Android ICU rejecting unescaped closing braces during parser regex initialization. The correction in `3c3dfb9` fixes the regexes, delivers task failure through `FutureTask.done` to the main-thread callback, and refreshes the library after a settled import. The cold-initialization and failure-delivery Android tests now pass. The official Gutenberg endpoint returned HTTP 503 and produced a recoverable error; browsing that endpoint was not verified.

Remaining gates include private HTTPS authentication and credential isolation, production-catalog search/pagination and format negotiation, cancellation/retry, malformed feeds, invalid TLS, interactive TalkBack and physical-handset behavior. Saved roots remain query-free. Do not imply support for DRM, purchases, every authentication system or every catalog dialect. [OPDS 1.2](https://specs.opds.io/opds-1.2) · [OPDS 2.0](https://specs.opds.io/opds-2.0) · [Calibre authentication configuration](https://manual.calibre-ebook.com/generated/en/calibre-server.html)

### Playback continuity

Residual FlashSR stalls, FlashSR-off starvation and Supertonic Emotion Pacing need separate matched device comparisons. Keep the passage, model/voice, speed, add-ons, route and thread count fixed. Exercise Holos, Supertonic and supported mixed adaptive roles independently. Voice previews must pause the book without mixing; only a deliberate Play resumes it.

Use Diagnostic to correlate audible gaps with first PCM, producer stage time, queue PCM, consumer-pending PCM, AudioTrack frames/head/underruns/refills and memory observations. Separately sampled buffers provide an estimate, not an exact acoustic silence measurement. Whole-process PSS and native heap allocations measure different things; temperature correlation alone does not establish causation. Preserve seek/cancellation, paragraph order and offline recipe correctness when making performance changes. The current emulator checks provide no new phone TTS timing evidence.

### #141 runtime adapters and compatible packages

Host LiteRT CPU/XNNPACK execution and compile/DEX experiments do not prove Android delegate execution. Implement LiteRT and QNN against compatible pinned artifacts, verify actual graph placement, and publish a device/model/provider matrix. Stage and validate packages before atomic activation; retain a working configuration on cancellation, corruption or initialization failure. Qualify Contextual Stress, Emotion Pacing, FlashSR, adaptive roles and voice encoding independently.

Distinguish confirmed unsupported hardware, unverified support, missing compatible packages, runtime failure and an adapter unavailable in this build. Keep unavailable choices visible with localized, accessible explanations. Use “Not supported on this device” / “Не підтримується на цьому пристрої” only for confirmed device incompatibility. Preserve Auto's NNAPI → XNNPACK → CPU chain and reading position; never label CPU fallback as GPU/HTP. [Accelerator evidence and qualification](ANDROID_ACCELERATOR_EVALUATION.md).

### Web articles, web-novel chapters and feed subscriptions

These are planned follow-ups, not implemented features of this candidate. URL import should retrieve bounded user-selected content, show a review before import, preserve supported chapter order and deduplicate confirmed imports. Track RSS, Atom and JSON Feed subscriptions separately, with explicit refresh, new/seen-entry, deduplication and removal behavior. Track URL intake in [#148](https://github.com/smyhlin/HolosReader/issues/148) and subscriptions in [#149](https://github.com/smyhlin/HolosReader/issues/149); do not promise universal site support.

### #142 Android remote client

The first Android slice exposes Speech → Narration server. It saves configuration only after a successful, bodyless capability GET, distinguishes authentication, certificate and protocol failures, rejects redirects, and excludes the endpoint and token from Android backup and device transfer. The default remains the local engine. The explicit narration action discloses the exact destination and changing origin or token removes the prior approval. Opt-in live playback runs after local chapter-cache lookup and uses the existing PCM consumer, audio focus, chapter/block events, and generation cancellation. Stop and seek disconnect the replaced request. Host loopback tests cover trusted discovery, bad certificates, hostname mismatch, redirects, ordered PCM, and truncated chunked responses. The Settings and playback entry paths compiled against SDK 35. Android audio, seek, highlighting, and settings interaction remain device gates.

Use the separate server project's versioned capabilities, authentication, stream framing, render-job and cancellation contract. The Android client needs a user-entered reachable HTTPS domain/IP endpoint over LAN, VPN or the public network, explicit disclosure of where book text goes and a connection test. Keep app-wide cleartext blocking. The isolated HomePC HTTP engine smoke qualifies only the engine path. Android acceptance must cover an invalid certificate and redirects that would send the token or book text to a different origin. Handle API 37 LAN permissions with the later SDK upgrade.

Verify live playback on Android for stale/out-of-order chunks, preserved position on stop, seek and disconnect, and server failure recovery. Save Audio confirms disclosure of the full current chapter, then submits one chapter through the v1 batch endpoint. It verifies job identity, chapter order and progress, and all three artifacts by length and SHA-256. The validator checks the PCM format, sample rate, source block IDs, speech offsets and pause spacing. Publication holds a write lease and installs the ready marker last at a fresh path so an interrupted replacement leaves the prior generation valid. With remote narration enabled, playback resolves the scoped private cache ahead of network access or local synthesis. A synthetic TLS-loopback run exercised the download and validated the saved seek offset again after the server shut down. Android audio, offline seek and highlighting without installed models still require runtime acceptance. Real-phone acceptance follows API availability; server containers, hosting and Linux/Windows deployment belong to the server project.

## Follow-up tracker

| Issue | State after this implementation pass |
| --- | --- |
| [#143 OPDS catalogs](https://github.com/smyhlin/HolosReader/issues/143) | OPDS 1/2 implementation, 23 focused JVM cases and two Android regressions pass. Public test-catalog navigation/acquisition/deduplication and offline EPUB reading passed on API 30. Private/production search, pagination, authentication, TalkBack and handset gates remain. |
| [#145 Library import lifecycle/storage](https://github.com/smyhlin/HolosReader/issues/145) | Retained session, cancellation, atomic cleanup, schema-7 index, and eight Android storage regressions verified on the PR #150 base. The follow-up repairs hashless identities on exact reimport. Three compiled instrumentation cases cover a schema-3 upgrade followed by immediate reimport, equal-length but different bytes, and detached recovery through the import session. The detached gate checks exact ordered spine paths and requires informed confirmation for books without a saved digest. The known-digest fixture also checks that legacy confirmation cannot override a digest mismatch. Execute the new cases and the confirmation dialog on Android, then complete the document-provider lifecycle checks. |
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
