# Changelog

## v6.1.3

### Ukrainian narration, adaptive voices & playback reliability

- Improve Ukrainian text normalization for mixed fractions (`1½`, `2¾`), decimal ranges (`1,5–2,5`), compact dimensions (`3×4 см`), clock times before quantities, ordinals, calendar expressions, and stress-mark handling across live Play and Save Audio.
- Fix adaptive narration role routing, live vs. offline recipe matching, Data Saver Opus/PCM block locking, Emotion Pacing active-network timeout accounting, Contextual Stress error reporting, A–B repeat edge cases, sleep timer fading, and LiteRT/ONNX fallback switching.
- Harden private voice enrollment error diagnostics (HTTP 409/422) and exact `.pt` / NumPy custom voice validation.

### EPUB parsing, footnotes, Authored Audio & reader UX

- Harden EPUB container/OPF/spine/TOC parsing (explicit XML namespaces, XML comments, `<collection>` scoping, UTF-16 SMIL, soft hyphens, and footnote/backlink resolution) and fix paginated selection, highlight refresh, and TalkBack focus behavior.
- Improve Authored Audio (SMIL) auto-advance, lock-screen seeking, clip-end stops, and listening-time accuracy.

### Local audiobooks, OPDS, dictionary & sync/backup

- Fix local audiobook import and playback across ZIP, MP3/ID3, M4B/MP4, and W3C manifests, including chapter offsets, missing durations, recovery after `MEDIA_ERROR_SERVER_DIED`, and scoped listening-checkpoint backup/restore.
- Fix OPDS series grouping (Unicode NFC, multi-author disambiguation, subtitles/extras, pagination, JSON byte lengths, and exact locale matching) and local/server dictionary morphology, pagination, and vocabulary context tracking.
- Harden Reading Sync (control-character outbox isolation, verified position-conflict display and retirement, annotation delete baselines) and portable library backup/restore (aligned 2.5M JSON value cap, unambiguous saved-view merge, transactional spine/TOC rebuild on locate/reattach, and post-commit cover restoration).

## v6.1.2

### LiteRT GPU acceleration & TTS probe

- Add first-class **HolosTTS GPU (LiteRT)** support directly in the **TTS Voice Model** selector with automatic OpenCL GPU detection, direct Hugging Face download, SHA-256 verification, and inline deletion.
- Add an on-device **Probe** benchmark in **Reading Settings → Audio → Performance & Acceleration** that measures real RTF per backend (LiteRT GPU, CPU, XNNPACK, NNAPI, QNN DSP), selects the fastest verified backend for **Auto**, greys out unsupported/fallback methods, and explains fallbacks honestly.
- Fix model switching so choosing an ONNX FP32/INT8 pack switches active inference cleanly without staying visually or functionally stuck on LiteRT, and reorganize Audio settings into clean **TTS Voice Model**, **Voice & Playback**, **Performance & Acceleration**, and conditional **Remote Server** sections.

### OPDS catalog overhaul & series grouping

- Automatically group multi-volume OPDS entries into **Series Cards** (supporting OPDS `<series>` metadata, `Series — Volume/File` titles, and inline `Vol.`/`Том`/`#` patterns) with cover, volume count, in-library progress (`✓ N/M`), volume range preview, and a **`Group series`** toggle chip.
- Add a dedicated **Series Volumes** drill-down view sorted naturally by volume number (including decimals like `Vol. 6.5`), with clean volume labels, per-volume Open/Download buttons, and **Download all / remaining** batch downloads.
- Deduplicate book detail dialogs when `summary` repeats the filename, tighten OPDS top-bar spacing, hide edit-only password removal hints when adding a new catalog, and restyle catalog form inputs as rounded themed fields.

### Menus, dialogs & reader UX polish

- Streamline **Library View** (single **Sort by** picker, conditional **Grid columns**, single-choice **Status Filter**), **Add Book** (clean labels and distinct icons), **HolosReader** menu (accurate active TTS model and theme subtitles), and **Reading Settings** (grouped Behavior cards, non-wrapping stepper units, Font section header).
- Upgrade **Book Search**, **Vocabulary**, **Annotations**, **Glossary**, and **Local Audiobook** dialogs to rounded themed surfaces with rounded search pills, hide empty-state export buttons, fix duplicate chapter number prefixes, add a custom reader text-selection toolbar, and improve first-chapter EPUB cover fallback.

## v6.1.1

### Narration, voices and pronunciation

- Set default adaptive narration role voices to **Bohdan (84)** for narrator, **Daryna (78)** for system/status blocks, and **Lada (3)** for dialogue across local and server catalogs.
- **Test & Speak** in **Stress Dictionary** now plays audio through an active remote narration server (using unsaved draft stress rules) in addition to on-device models, and shows clear guidance if neither is configured.
- Under metered **Data Saver**, single-voice Supertonic now upgrades to an available 48 kHz Opus-capable mixed profile for both Live Play and Save Audio before binding the job and cache identity.
- Preserve newly committed server chapters and timing sidecars in offline storage management, make **Prune Stale** digest-aware, pin single-voice `recipePrecondition` across retries/Opus, and refresh offline availability on idle speed changes.
- Unify Authored Audio and TTS playback ownership, fix MediaSession speed progress, keep paused audiobooks paused on speed changes, align paragraph stepping and A–B repeat with spoken queues, and preserve last heard position on chapter-end stalls.

### EPUB import, sync, OPDS and reader polish

- Improve EPUB metadata import: skip non-author creator roles (`trl`, `ill`) when picking a fallback author, preserve literal text inside `<![CDATA[...]]>` (including comment-like sequences) while stripping XML processing instructions, exclude EPUB 3 `set` collections from series names, and support BOM-less UTF-16 `container.xml`.
- Harden Reading Sync and annotations: rehydrate zero-checkpoint outbox scopes, restore queued re-imported notes/bookmarks, resolve cross-edition anchors, preserve original `createdAtMs` across coalesced edits, and export unplaced notes cleanly in Markdown and JSON.
- Improve OPDS catalogs with NFC-normalized page filtering, terminal mount detection, and undated cover revalidation.
- Keep verified update downloads available across app returns, preserve stress/glossary drafts after invalid input, follow narration by visible spread in paginated mode, and improve contrast, large-text layouts, reduced motion, and accessibility controls.

## v6.1.0

### Read and organize

- Import FB2, TXT, Markdown, HTML and RTF as reflowable books alongside EPUB. The text import preview lets you check or change the detected encoding before importing.
- Organize books into collections and series. Search within a book, jump to EPUB landmarks and print page numbers when supplied, and open footnotes without losing your place.
- Highlight passages, add notes and export annotations as Markdown or JSON. Spoilerless X-Ray helps you revisit terms and names without revealing later passages.
- Set a separate reader theme, adjust palettes and backgrounds, use a reading ruler, and open illustrations in a gallery. Reduce Motion and optional reading-time tracking let you choose how the reader behaves.

### Listen and save audio

- Use the reader's audiobook controls for supported local audio or EPUB media overlays. For synthesized narration, adaptive voices can distinguish narration and dialogue, and mixed-language handling better preserves English spans in Ukrainian text.
- With a compatible HolosReader Server, use supported remote narration modes, including compressed live audio and chapter downloads. Playback can use compatible audio saved by previous versions and keeps the selected local WAV when seeking across chapters.
- Export cached narration as M4B. Highlighting follows timing when available and falls back to sentence or paragraph alignment when precise word timing is unavailable.

### Browse, sync and restore

- Keep multiple OPDS catalogs, browse covers and sections, download in the catalog, and reopen a verified local copy of the selected edition after a catalog refresh.
- Look up words with local dictionaries or an opted-in server dictionary, and keep vocabulary in the personal glossary. Local lookup can still be used when a server lookup misses.
- Use a compatible HolosReader Server to sync reading positions, bookmarks and annotations. Sync keeps owner accounts and editions distinct, preserves unresolved local positions and handles retries without confusing a full server with an offline one.
- Portable backups preserve more of a large library, including its notes and books, and report omissions instead of silently dropping data. Interrupted restore and sync operations better protect data already on the device.
