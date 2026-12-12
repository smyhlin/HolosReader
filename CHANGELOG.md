# Changelog

## Unreleased

- Keep verified update downloads available when you return to the app. Retry a signed release draft without replacing its APKs.
- Preserve stress rules during previews and glossary drafts after invalid input. Distinguish dotted and plain I in remote translations. Long Unicode device names no longer block Reading Sync.
- Keep paused audiobooks paused when changing speed. Show exact quarter-step rates, support keyboard and accessibility seeking, and clear expired sleep timers.
- Keep the Play button in sync after a quick pause. If audio output stalls at chapter end, preserve the last heard position instead of advancing or marking the book finished.
- Follow narration and navigate by the visible spread in paginated mode. Cancel interrupted chapter transitions and sheet drags without carrying motion into the next action.
- Improve contrast, large-text layouts, reduced-motion behavior and accessible controls in the library, reader, narration player, settings and statistics.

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
