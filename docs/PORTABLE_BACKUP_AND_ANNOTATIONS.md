# Portable Library Backup, Transactional Restore & Annotations

This document defines the portable archive contract (`#190`) and local annotation export/anchoring behavior (`#215`).

## 1. Portable Library Backup Schema

Archives are standard ZIP files (`format = "holos-library-backup"`) exported and imported through Android's document picker. Reader exports schema v2 and can still restore schema v1. Older Reader versions that support only v1 cannot open a v2 backup.

### Archive Layout
- `manifest.json`:
  - `schemaVersion`: `2` for new exports; `1` remains readable
  - `format`: `"holos-library-backup"`
  - `createdAt`: ISO-8601 UTC timestamp
  - `appVersion`: exporting app version
  - `includePublications`: boolean (`false` by default; explicit opt-in)
  - `payloadSha256`: SHA-256 hex digest of `library.json`
  - `excluded`: documented list of excluded sensitive/local categories
  - `counts`: `{ books, bookmarks, annotations, readingActivityDays, publicationsIncluded }`
  - `publicationFiles`: map of `bookId -> { entryName, sha256, sizeBytes }` (only populated when `includePublications = true`)
- `library.json`:
  - `books`: book metadata, `contentSha256`, reading progress (`lastChapterIndex`, `lastBlockIndex`, `lastReadAtMs`), `status`, `tags`, `readingTimeSec`, `spineHrefs`
  - `bookmarks`: book-scoped bookmarks with revision-safe `locatorJson`
  - `annotations`: highlights and notes with `kind`, `colorHex`, `noteText`, `quote`, `spineIndex`, `blockIndex`, UTF-16 `startOffset`/`endOffset`, `locatorJson`, `createdAtMs`, `updatedAtMs`. A v2 entry whose identity was verified by Reading Sync can also contain `syncIdentity: { ownerScope, syncId }`; these are opaque account-scoped IDs, not credentials, server URLs, or revisions.
  - `readingActivity`: daily `{ dayKey, seconds, pages }` aggregates
  - `preferences`: strictly allowlisted non-sensitive reader preferences (`PortableLibraryBackup.SAFE_PREFERENCE_KEYS`)
- `publications/<bookId>.epub`: optional original EPUB files included **only** when the user checks "Include original EPUB files".
  A backup can include up to 10,000 original EPUB files. For larger libraries, turn off this option to export reading data without the EPUBs.

### Documented Exclusions
The following categories are **never** included in portable backups (and are also excluded from Android cloud backup via `data_extraction_rules.xml`):
1. `server_credentials_and_tokens` — `reader_server.xml`, Bearer tokens, private LAN URLs, and remote auth secrets.
2. `custom_voices_and_embeddings` — `custom_voices/` WAV samples and `.npy`/`.bin` speaker embeddings.
3. `offline_audio_cache` — `offline_chapters/` pre-rendered WAV/IDX audio cache.
4. `onnx_models_and_dictionaries` — downloaded TTS/ONNX add-on bundles and local G2P binaries.

## 2. Transactional Restore & Conflict Policy

1. **Pre-flight Validation & Preview**: Before mutating any local data, `inspectArchive` verifies ZIP integrity, path-traversal safety, `format`, the supported schema version, `payloadSha256`, and every declared publication entry's presence, size, and SHA-256 checksum. Missing, truncated, or partial archives are rejected with `BackupValidationException`.
2. **Crash-Recoverable Atomic Restore**: Included EPUB files are staged to `restore-<gen>-<idx>.stage`, fsynced, SHA-256 verified on disk, and published to immutable generation-versioned filenames (`pub-<gen>-<stem>.epub`) **before** SQLite commits; pre-existing publication files are never deleted or overwritten before commit. All book rows (referencing the verified immutable filenames), spine/TOC, bookmarks, annotations, reading activity, and a `backup_restore_state` commit journal (pending safe preferences and superseded filenames) commit in a single SQLite transaction. On cancellation (`BackupCancelledException`) or any error before commit, SQLite rolls back and all newly created generation files are deleted, leaving the prior library and preferences intact. After commit—or idempotently on restart via `BookDatabase.onOpen`—pending safe preferences are committed synchronously and superseded/orphaned files are removed, guaranteeing the reader always opens either the consistent old generation or the fully verified new generation.
3. **Duplicate Import & Conflict Handling (Never Silently Overwrite Newer Notes)**:
   - Books match by content SHA-256 (including the verified EPUB checksum when book metadata has no hash) or archive book ID, merging tags, max reading time, and newest progress without duplicating rows. Books restored without embedded EPUBs remain detached and ready for original-book reattachment (`relinkBookFile`).
   - Bookmarks deduplicate by `(bookId, chapterIndex, blockIndex, excerpt)`.
   - Reading activity merges per `dayKey` with `MAX(local, backup)` so duplicate imports never double-count.
   - Annotations with a v2 sync identity can match only the same account scope and note ID. Restoring does not approve a server or create a server revision; Reading Sync verifies the identity with that account. An already confirmed deletion for that account is not resurrected.
   - Local annotations without sync identity match only other unlinked local annotations by stable anchor (`spineIndex`/`spineHref`, `blockIndex`, UTF-16 offsets, `quote`). A v1 backup cannot identify its original sync account. Review any local copies alongside synced notes in Annotations; Reader does not silently link or delete them:
     - Identical note & color → `SKIPPED_DUPLICATE`.
     - Local `updatedAtMs > backup.updatedAtMs` → `KEPT_LOCAL_NEWER` (never overwritten).
     - Backup `updatedAtMs > local.updatedAtMs` → `UPDATED_FROM_BACKUP`.
     - Equal timestamps with diverging note/color → `CONFLICT_PRESERVED_BOTH` (keeps local intact and inserts backup copy so no note text is lost).

## 3. Portable Annotation Export & Revision-Safe Anchoring (`#215`)

- **Generation-Bound Chapter Resolution**: `ReaderActivity` loads and resolves chapter annotations off the UI thread via `ChapterAnnotationResolver.resolveForChapter(...)` and commits them via `ChapterAnnotationState` bound to `(bookId, spineIndex, chapterGen, refreshGen)`. Rapid chapter switches, same-block transitions (`A/0 -> B/0 -> cold A/0`), and recycled `ListView` rows cannot leak stale highlights across chapters.
- **Reflow & Revised Editions**: Highlights use UTF-16 code unit spans (`PublicationLocator`) and dynamically recompute line rectangles in `HighlightTextView.onDraw(...)` across font/spacing reflows. When a revised edition shifts blocks or chapters, `PublicationLocatorResolver` relocates the highlight; if the passage was deleted, the annotation remains visible in `AnnotationsDialog` with an unresolved indicator and its original quote and note.
- **Export Formats**: Local SAF export supports Markdown and versioned JSON (`schemaVersion = 1`) with W3C Web Annotation `TextQuoteSelector` (`exact`, `prefix`, `suffix`) and `TextPositionSelector` (`start`, `end`) alongside `locator`, containing zero server tokens or local file paths.
