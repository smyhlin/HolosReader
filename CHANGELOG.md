# Changelog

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
