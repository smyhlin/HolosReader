# HolosReader user guide

**English** · [Українська](USER_GUIDE.uk.md) · [README](../README.md) · [Troubleshooting](FAQ.md)

[Install](#install-and-verify) · [Import](#import-books-and-audiobooks) · [Read](#read-and-find-your-place) · [Listen](#listen-with-a-voice-model) · [Save audio](#save-audio-for-offline-use) · [Back up](#back-up-and-move-your-library) · [Connect a server](#optional-your-own-server)

## Install and verify

Download the `arm64-v8a` APK for a 64-bit ARM phone, or the `universal` APK if you are unsure, from the same [GitHub release](https://github.com/smyhlin/HolosReader/releases/latest) as `SHA256SUMS`. HolosReader requires Android 10+. Before opening the APK, check its SHA-256 from the download directory:

- **Linux:** `sha256sum -c --ignore-missing SHA256SUMS` — your APK's filename must appear with `OK`.
- **macOS:** `shasum -a 256 'your-file.apk'` — compare with the line for that filename in `SHA256SUMS`.
- **Windows PowerShell:** `Get-FileHash -Algorithm SHA256 'your-file.apk'` — compare the hash with the same line (letter case does not matter).

Replace `your-file.apk` with the filename you downloaded. If the entry is missing or the hashes differ, don't install it. Download both files again from the same release. Open the verified APK in Android and grant the installation permission only to the app you use to open it, if prompted. For later releases, use the library menu **About → Check for updates**; the built-in updater verifies the downloaded APK against the release checksum before opening Android's installer.

If you leave Reader during the download, return to the library and tap **Install** when prompted. Reader rechecks the APK before opening the installer. If the cached file has changed or disappeared, retry the download.

## Import books and audiobooks

In the library, tap **+** to open **Add Book**. **From local file** uses Android's picker and can select more than one file. **From Google Drive** opens the installed Drive app; **Import book folder** scans the chosen folder and its subfolders. HolosReader keeps its own local copy. Deleting a library entry removes that copy and its library data, not the original file you selected.

| Type | What HolosReader opens |
| --- | --- |
| EPUB | DRM-free EPUB 2/3 as reflowable text. Basic book formatting, images, tables and navigation are supported; it does not reproduce every publisher layout or run book scripts. |
| Converted text | FB2, single-book `.fb2.zip`, TXT/`.text`, Markdown (`.md`/`.markdown`), HTML (`.html`/`.htm`/`.xhtml`) and RTF. The importer makes a local EPUB, not a pixel-for-pixel copy. Check the TXT encoding or the RTF preview when offered; use folder import for HTML with nearby local illustrations. |
| Local audiobooks | M4B/M4A, MP3 and compatible local audiobook archives (`.zip`, `.audiobook`, `.lpf`), including supported W3C audiobook packages with their tracks inside. The separate audiobook player uses the recorded tracks and available chapter markers; these entries are not text for TTS. |
| Not supported | PDF (including scanned pages/OCR), Kindle MOBI/AZW, CBZ/CBR, DAISY, Word documents, standalone Web Publication manifests and DRM such as Readium LCP. Ask for a DRM-free EPUB or export supported text from the original source. |

**From web URL** previews a public HTTPS article or up to five static pages (one URL per line) before saving the selected text as a local EPUB. It does not run scripts, sign in, fetch illustrations or follow chapter links. **From pasted text** makes a book out of text you paste and title yourself.

In **Feed subscriptions**, add an HTTPS RSS, Atom or JSON Feed URL, preview it and subscribe. Open a subscription and use **Refresh feed** to check for changes; opening the list does not refresh it. **Plan offline download** queues selected new entries; **Offline queue** shows progress and allows resuming, retrying or cancelling. Open a **Revised** saved entry to review the diff before replacing its text. Leaving a feed or losing an entry from the feed does not remove a saved book. See [web and feed import](WEB_IMPORT.md).

### Download from an OPDS catalog

1. Open **+ → OPDS catalogs → Add OPDS catalog** and enter the catalog's HTTPS feed URL. Reader supports OPDS 1.2 (Atom) and 2.0 (JSON) for catalogs offering direct EPUB downloads.
2. If asked to sign in, use the catalog's HTTPS Basic username and password. Saving them is optional. OPDS sign-in is separate from narration and Reading Sync, and credentials are not sent to a different origin.
3. Browse or search when the catalog offers search. Choose **Download EPUB** and open the saved book from your library later, even offline. A catalog may list other media or lending links that Reader cannot download. If a catalog reports that an edition changed, refresh and choose it again.

If your [HolosReaderServer](https://github.com/smyhlin/HolosReaderServer) operator enables OPDS, add `https://your-server.example/v1/opds/catalog.xml`. For a protected Holos catalog, use `reader` as the Basic username and the server access token as the password. The catalog exposes the operator's configured EPUB shelf read-only; it does not upload your books or sync your library.

## Read and find your place

- **Library:** switch between grid and list, search by title, author or tag, and use **Collections**, series, status filters and **Saved Views**. Long-press a title to select books for bulk actions. **Select All** applies to the current results. Edit a book's metadata to correct its title or series order without changing the source file. **Reading Statistics** shows activity and streaks.
- **Reader:** tap the center for toolbars. Use the quick controls for brightness and text or open **Reading Settings** for fonts, margins, line spacing, themes, a separate reader palette/background and a reading ruler. Under **Behavior → Reading layout**, switch between scrolling, paginated reflow or an adaptive spread on wide screens. The E-Ink low-motion profile and static page buttons are under **Behavior** as well.
- **Navigation:** pull past the edge of a chapter in scroll mode, use **Contents and bookmarks**, or jump with the book-wide scrubber. Reflowed page counts can change with the display or font; a book's available print-page labels are separate. In Contents, search by chapter title, clear the filter or jump to the current chapter. Use the **Search** tab for words in the book rather than chapter titles. Non-linear sections can appear in Contents without being visited in sequence. Jumping to the last chapter saves your position without automatically marking the book finished.

### Notes, dictionary and glossary

- Select text to create a **highlight** or **note**. Use **Annotations** to find, edit or export them to Markdown or Web Annotation JSON. If a changed edition no longer has the passage, the annotation may remain visible without a jump target; its saved quote and note are still available.
- For a word, open **Dictionary / Translate** from the reading controls or text selection. Local lookups work offline with an available dictionary pack. **Save word** adds a vocabulary card; open **Vocabulary** to review it, jump back to its source or export Markdown/CSV. Server lookup and translation, if configured, need their own opt-in in **Server dictionary settings**. Keep external translation disabled unless you intend to send the selected text to an upstream provider through your server.
- Open **Glossary** from Contents or a selection. **Spoilerless X-Ray & Glossary** shows references up to the current reading point when that point can be resolved. You can add entries and facts to this edition and explicitly reveal hidden material. Vocabulary cards and authored glossary facts are separate from annotations.

## Listen with a voice model

At first launch, choose **On-device narration** or **Not now**. Later, open the library menu **TTS Model** or **Reading Settings → Audio → Active TTS Model**. The recommendation is a starting point based on estimated device capabilities, not a speed or quality guarantee.

| Model | When to try it |
| --- | --- |
| **HolosTTS INT8 (Fast)** | A smaller 24 kHz Ukrainian model; try it first if FP32 is slow to start or your phone has limited storage or memory. |
| **HolosTTS FP32 (Studio)** | Full-precision 24 kHz Ukrainian synthesis, with higher storage and memory requirements. Both Holos variants have the same built-in voice catalog and accept custom Holos voices. |
| **Supertonic 3** | Multilingual 44.1 kHz synthesis with ten styles (`F1`–`F5`, `M1`–`M5`), adjustable quality steps and an experimental **English Words Pronunciation** option for mixed text. |

Download sizes are shown in the model selector. Downloads can continue via Android's foreground transfer notification while you read or switch apps. Once installed, local voices do not require the network. To use HolosReader in other apps, select it in Android's **Text-to-speech output** settings, if your device exposes them, and test an installed on-device voice there.

### Player, roles and pronunciation

Use the timeline with touch, a keyboard or accessibility controls. You can change the speed of a paused local audiobook without resuming it. Sleep timers are one-shot: when the time runs out or the selected chapter ends, the picker returns to **No Timeout**.

- Tap **Play** on the mini-player or open the audio sheet. **AUTO** advances chapters; **A–B** repeats a section of the current chapter. Use the speed control, seek bar and sleep timer (including end of chapter). Background playback uses Android media controls, so lock-screen and headset actions depend on Android and the device. You can browse text while listening and use the return-to-narration control to rejoin it.
- **Adaptive voices** lets you assign a narrator, a dialogue voice and a system/status-box voice (by default: **Bohdan (84)** for narrator, **Daryna (78)** for system/status blocks, and **Lada (3)** for dialogue when available). Locally you can mix voices from installed models. Roles are inferred from the book's text and markup, not a character-by-character cast. Compatible remote role assignments depend on what the server advertises.
- **TTS Highlighting** offers a word preference, paragraph mode and Off, plus style and color. Word-level alignment is not guaranteed: depending on the source, highlighting can use a span, a paragraph or an estimated word position. Some compatible server profiles provide verified **spans**, not individual words. This setting is separate from permanent highlights you add yourself.
- **Authored Audio (Media Overlay)** appears when the chapter has usable embedded EPUB SMIL audio. Tap it to switch between the publisher's recording and generated TTS. Available clips and alignment depend on what the book supplies. Local audiobooks have their own player.
- The library menu **Stress Dictionary** opens the pronunciation editor. Put `+` **after** the stressed vowel (`ка+ва` → `ка́ва`, `замо+к` → `замо́к`) or use a replacement (`Сюань=Сюа+нь`). Tap **Test & Speak** to preview the normalized text, stress, IPA and speech using your draft rules before saving — this works both with an on-device model and with an active remote narration server. Your rules take precedence over inferred stress for matching text.

Under **Reading Settings → Audio → Optional ONNX Add-ons**, install only what you need. **FlashSR** processes Holos audio at 48 kHz; it does not enhance standalone Supertonic narration. **Ukrainian Emotion Pacing** adjusts tempo and pauses, not the speaker's identity, and may misread a passage. **Contextual Stress** can help distinguish Ukrainian homographs but does not replace manual overrides. With the **On-Device Voice Cloner** installed, choose **Clone Voice from WAV Clip** and name the new Holos voice. Use a clean 5–15 second uncompressed 16-bit PCM WAV (mono or stereo) you have permission to use. For a supported 256-value Holos vector (`.pt`, `.npy`, `.bin`), use **Import Cloned Voice** in the audio sheet's voice picker. Supertonic uses its own styles. See [models and add-ons](ONNX_MODELS_AND_ADDONS.md).

## Save audio for offline use

1. Open a text chapter, open its audio sheet and select **Offline Chapter Audio**. Reader generates the selected narration locally or asks your active compatible server to render it. Wait until the chapter is ready; starting a render does not save a playable chapter.
2. A verified download for the selected narration can play without the server or active model. Voice, model, speed, pronunciation or add-on changes can make a saved chapter no longer match your current choices. When offered, **Play previous download** (or **Play legacy download**) explicitly uses the older audio as recorded. It does not change your active voice or contact the server.
3. Use **Export Narration (M4B)** to make a shareable AAC audiobook with chapter markers. Save the current chapter first; **Export Full Book** requires matching, verified audio for all chapters the export dialog lists. These files are separate from the app's chapter cache.

To reclaim space, go to **Reading Settings → Audio → Offline Audio Cache → Offline Audio Storage by Book**. Inspect usage, clear a book's audio, prune stale files or clear the cache. Playback/rendering in progress is protected from cleanup. Pruning stale files can remove previous downloads: listen to or export any you still need first.

## Back up and move your library

Use the library menu **Backup & Restore → Export Backup** to make a portable ZIP (`holos-library-backup.zip` by default; also referred to as a `.holosbackup`). It contains library records, positions, bookmarks, annotations, tags, reading activity and selected settings. Tick **Include original EPUB files** if you want eligible publication files included; keep original text and audiobook files separately. The archive can contain private notes and book excerpts: store it somewhere you trust.

Use **Backup & Restore → Restore** and review the verified preview before choosing **Merge** or **Replace**. Merge is the safer starting point for an existing library. Replace substitutes the backed-up library; export a separate backup before using it. If an imported book shows a missing file, open that entry and select the matching original to reattach it and keep the library record. Reader can read v1 backups, but those don't link notes to a sync identity and may restore separate copies.

The archive does not carry server credentials, OPDS logins, voice samples/embeddings, downloaded models or cached audio. Vocabulary cards/review history and authored glossary entries/facts aren't included either; export vocabulary separately if you need it. See the [backup and annotation contract](PORTABLE_BACKUP_AND_ANNOTATIONS.md).

## Optional: your own server

Set up [HolosReaderServer](https://github.com/smyhlin/HolosReaderServer) separately. The server operator installs the models and enables the features they want to offer.

1. Open **Reading Settings → Audio → Narration server** (also offered on first launch). Enter the server's **HTTPS origin**, for example `https://reader.example.net`, and paste the access token separately. Use **Discover on LAN** only to find an address; review it before proceeding. If you deliberately use **Private LAN without HTTPS**, confirm it only on a trusted local network: someone on that network could read or change the token, book text and audio. Never use cleartext to work around a TLS error.
2. Tap **Test and save**. Testing checks the connection without sending book text. Confirm **Enable remote narration** and its text-sharing prompt if you want it. Choose a supported voice; **Check Server Models** lists what the connection supports. **Use on-device narration** switches back without removing the saved connection.
3. Under **Server streaming quality**, **Automatic** adjusts to the network; **Data saver** prefers economical Opus even on Wi-Fi; **High quality** requests lossless PCM16 even on mobile data. Available transports depend on the server and voice. Data saver asks before using PCM for live playback on a metered network and can block PCM downloads there. **Offline Chapter Audio** needs authenticated server-side saving enabled. FlashSR, contextual stress, Dynamic Emotions and narration controls can depend on compatible Play and Save profiles; an unavailable combination isn't silently replaced with a different voice or synthesis mode.

### Reading Sync

In the saved server dialog, **Enable reading sync** appears if sync is supported and a token is saved. On each device, verify the intended server and use a token for the same owner. Import the same edition of each book on each device, then use **Sync now**. Sync is off by default and runs independently of remote narration. It exchanges reading positions, bookmarks and annotations (including notes, quotes and short position excerpts), not books, audio, models or reading statistics. Local edits are still available offline. A new origin or token needs renewed consent.

If changes conflict, choose the position you intend to use or review the saved versions of an annotation/bookmark; keeping both is offered where applicable. Reader does not choose by device clock. After a server history rollback, read the recovery prompt and use **Recover reading sync → Verify and review** before resending old changes. Don't use sync as a substitute for a backup. See [sync design](sync-design.md) and [troubleshooting](FAQ.md).
