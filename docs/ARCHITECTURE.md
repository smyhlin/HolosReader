# HolosReader architecture

The production app uses Android framework UI and media APIs, Kotlin, SQLite and ONNX Runtime. A local book, its reading state and an installed voice can work without a server. The optional server features have independent opt-ins and do not own the on-device library.

## Source map

| Area | Responsibilities and entry points |
| --- | --- |
| `app`: library and formats | `ui/LibraryActivity` and `ui/LibraryImportSession` drive local and remote import. `epub/BookImportRegistry` classifies staged files, converting supported text formats into local EPUB packages and delegating audio packaging to `audiobook/LocalAudiobookImporter`. `epub/BookDatabase` indexes the library, book spine and navigation in SQLite; imported content identity supports deduplication and relinking. |
| `app`: reading and references | `epub/EpubStreamingParser` parses and builds display blocks; `ui/ReaderActivity` coordinates scroll/paginated reflow, navigation and playback following. `epub/PublicationLocator` and its resolver use safe UTF-16 positions and quote/context anchors for search, annotations, bookmarks and sync. Dictionary packs and vocabulary live in `dictionary/`; spoiler-aware, edition-scoped X-Ray and authored facts live in `glossary/`. |
| `app`: sources and backups | `opds/` implements HTTPS catalogs and acquisitions; `web/` handles article previews, feed state and queued serial downloads. `epub/PortableLibraryBackup` and `epub/SqliteLibraryBackupStore` implement streaming ZIP export/restore with checksum checks and transactional publication; portable backup and sync have separate data contracts. |
| `app`: audio and pronunciation | `tts/TtsPlaybackController` coordinates local/remote synthesis and saved chapter audio. `tts/ReaderAudioService` owns Android foreground playback, focus and the media session. Publisher SMIL playback and imported audiobook playback have separate controllers. `g2p/` prepares Ukrainian text, applying user stress rules before contextual, dictionary and neural decisions. |
| `holos-onnx` | ONNX wrappers for HolosTTS (24 kHz), Supertonic 3 (44.1 kHz) and optional model components such as FlashSR, contextual stress, emotion classification and Holos speaker encoding. |
| `app`: self-hosted connection | `remote/ReaderApiV1` and `remote/ReaderServerSettings` negotiate and bind capabilities to a verified endpoint. `remote/ReaderChapterRender` and `remote/RemoteSaveService` manage render/download jobs. `remote/ReaderSyncController` and `remote/ReaderSyncCoordinator` handle opt-in, queue, revisions, recovery and conflicts. Server models and storage are owned by [HolosReaderServer](https://github.com/smyhlin/HolosReaderServer), not by the APK. |
| `app`: updates | `update/GitHubUpdater` selects the matching release ABI, verifies download bytes against `SHA256SUMS` and hands the staged APK to Android through a framework `ContentProvider`. Android enforces the installed app's signing identity. |

## Boundaries to preserve

- **File intake and restoration:** use Android's document picker rather than filesystem-wide access. Preserve the user's source file. Validate staged imports before publishing and verify backup payloads and publication hashes before replacing data. Don't equate parsed metadata with a readable publication. Keep reattached book identity and annotations.
- **Reading anchors and completion:** distinguish viewport and playback anchors, and navigation/checkpoint events from actual completion. Use verified locators when moving between editions; an unresolved annotation remains available without a misleading jump target.
- **Audio resource ownership:** retire native engine/add-on sessions off the UI thread after the last lease returns. Acquire foreground media/audio focus before playback, and retain generation-scoped cancellation and sleep timers through seek and startup. Keep authored audio, local audiobook playback and synthesized narration distinct.
- **Saved audio and timing:** verify audio, block index and recipe before publishing a new generation. Do not overwrite an earlier valid download with partial data or use it implicitly for a different active narration. A timestamped speech span is not word alignment; failed/absent timing can use coarser or estimated highlighting without invalidating otherwise verified audio.
- **Remote privacy:** separate HTTPS connection testing and enabling text transmission for narration. A confirmed private-LAN HTTP origin is an explicit exception, not a TLS fallback. Scope credentials to their intended origin. Keep Reading Sync and server dictionary controls separate, and resolve sync conflicts by revision, not device time.
- **Build constraints:** production uses no AndroidX. Keep asset `noCompress` for `gz` and `onnx` so runtime readers can stream or memory-map assets directly. [LiteRT diagnostics](LITERT.md) are an opt-in evaluation build with separate dependencies and SDK requirements, not a production backend requirement.

## Toolchain and verification

See [Contributing](../CONTRIBUTING.md) for local build prerequisites and commands. `app/src/test/kotlin/` holds JVM tests and `app/src/androidTest/kotlin/` holds device/instrumentation checks. JVM tests run against Android stubs; use pure Kotlin for code that doesn't need Android and an isolated loopback fixture for HTTP tests. Use device checks for framework behavior such as SQLite upgrades, media, pickers and installation.

[Build APK CI](../.github/workflows/build-apk.yml) is for development checks and smoke artifacts; its debug-signed release smoke is not an official update. The [release workflow](../.github/workflows/release.yml) takes `versionName` and `versionCode` from source on `main` and uses the persistent release key for the official build. It stages a draft with the signed `arm64-v8a` and `universal` APKs, `SHA256SUMS` and `SOURCE.json`. Publication is a separate maintainer decision; the updater sees published releases, not development artifacts or drafts.

A retry at the same `main` commit verifies the draft in place instead of comparing it to a rebuild. It checks all four downloaded assets against GitHub's digests, reconstructs the checksums and source manifest, and verifies both APKs against the release certificate, application ID and source versions. An incomplete, inconsistent, published or wrong-commit release stops the workflow without changes.

Related contracts: [portable backup and annotations](PORTABLE_BACKUP_AND_ANNOTATIONS.md), [Reading Sync design](sync-design.md), [Reader API](https://github.com/smyhlin/HolosReaderServer/blob/main/docs/reader-api-v1.md), [web and feed import](WEB_IMPORT.md) and [model/add-on inventory](ONNX_MODELS_AND_ADDONS.md).
