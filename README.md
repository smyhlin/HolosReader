# HolosReader

An Android reader for books you want to read, listen to, or do both. Read EPUBs offline, or download a voice model and have your phone narrate the text. Ukrainian speech, including pronunciation rules you can edit, is built into the reading experience. A self-hosted server is optional.

**English** · [Українська](README.uk.md) · [User guide](docs/USER_GUIDE.md) · [FAQ](docs/FAQ.md) · [Download for Android](https://github.com/smyhlin/HolosReader/releases/latest)

## Install and open a book

1. On [GitHub Releases](https://github.com/smyhlin/HolosReader/releases/latest), download the APK for **Android 10 or later**. Choose `HolosReader-v<version>-arm64-v8a.apk` for a 64-bit ARM device, or `HolosReader-v<version>-universal.apk` if you are unsure or use an x86_64 emulator. The universal build includes ARM64, ARMv7 and x86_64.
2. Compare the APK's SHA-256 with the entry for that exact filename in `SHA256SUMS` from the same release. See [verification commands](docs/USER_GUIDE.md#install-and-verify). Open the verified APK; Android may ask you to allow installations from the app you opened it with. You can revoke that permission afterward.
3. In the library, tap **+ → From local file**. Pick a book and start reading. To listen, pick **On-device narration** and download a model, or choose **Not now** and set one up later under **Reading Settings → Audio**.

You can check for an in-place update from **About → Check for updates**. If Android rejects an update, [back up your library before uninstalling anything](docs/FAQ.md#android-wont-install-the-apk-or-update).

## What you can do

- **Build a library.** Read DRM-free EPUB 2/3 and import FB2 (including single-book FB2.ZIP), TXT, Markdown, HTML/XHTML and RTF. Listen to local M4B/M4A, MP3 and supported audiobook archives in a separate player. Bring in books from a folder, OPDS, an HTTPS web article, a feed or pasted text. See the [format and import limits](docs/USER_GUIDE.md#import-books-and-audiobooks).
- **Read your way.** Scroll or turn reflowed pages, set typography and colors, find passages, and keep bookmarks, highlights and notes. Look up words offline, save them for review, or use the book's spoiler-aware X-Ray and glossary to remember a character or term.
- **Listen on the device.** Choose Ukrainian HolosTTS (INT8 or FP32) or multilingual Supertonic 3. Assign voices to narrator, dialogue and system messages; tweak Ukrainian stress; save chapter audio for a trip or export verified saved narration to M4B. Books with supported publisher audio offer a separate **Authored Audio** mode.
- **Use your own server if you want.** [HolosReaderServer](https://github.com/smyhlin/HolosReaderServer) can stream narration, render downloadable chapters and optionally sync reading positions, bookmarks, highlights and notes. Its read-only OPDS catalog is a separate way to download EPUBs. See [pairing, privacy and sync](docs/USER_GUIDE.md#optional-your-own-server).

No account or server is required to read local books or use installed on-device voices. Imports from the web, downloads and update checks use the network; optional remote functions send only the data needed for the chosen workflow. See [what leaves your device](docs/FAQ.md#what-leaves-my-device).

## Screenshots

<table>
  <tr>
    <td width="33%"><img src="docs/screenshots/library-grid.webp" alt="Library cover grid" width="225"><br>Library grid</td>
    <td width="33%"><img src="docs/screenshots/library-list.webp" alt="Books in the library list" width="225"><br>Library list</td>
    <td width="33%"><img src="docs/screenshots/import-sources.webp" alt="Book import sources menu" width="225"><br>Import sources</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/reader-view.webp" alt="Book open in the reader" width="225"><br>Reading view</td>
    <td><img src="docs/screenshots/toc-bookmarks.webp" alt="Contents with current position and a Bookmarks tab" width="225"><br>Contents and bookmarks</td>
    <td><img src="docs/screenshots/audio-player.webp" alt="Remote narration controls with a highlighted passage" width="225"><br>Remote playback with span highlighting</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/tts-models.webp" alt="On-device voice model selection" width="225"><br>Voice models</td>
    <td><img src="docs/screenshots/adaptive-voices.webp" alt="Voice settings for narration roles" width="225"><br>Adaptive voices</td>
    <td><img src="docs/screenshots/onnx-addons-highlight.webp" alt="Optional ONNX modules and highlight preferences" width="225"><br>ONNX add-ons and highlight preferences</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/custom-stress.webp" alt="Ukrainian pronunciation rule editor" width="225"><br>Custom stress</td>
    <td><img src="docs/screenshots/opds.webp" alt="Books available to download from an OPDS catalog" width="225"><br>OPDS 1.2 catalog over HTTPS</td>
    <td><img src="docs/screenshots/server-connection.webp" alt="Active narration server with an unencrypted connection warning" width="225"><br>Private LAN connection (HTTP)</td>
  </tr>
</table>

The highlight setting is a preference, not a guarantee of exact word alignment. [Available timing depends on the playback source](docs/FAQ.md#why-does-the-highlight-follow-a-passage-rather-than-every-word).

## More documentation

- **Using the app:** [English guide](docs/USER_GUIDE.md) · [Український посібник](docs/USER_GUIDE.uk.md) · [English FAQ](docs/FAQ.md) · [Часті запитання](docs/FAQ.uk.md)
- **Details:** [Voice models and ONNX add-ons](docs/ONNX_MODELS_AND_ADDONS.md) · [Web and feed import](docs/WEB_IMPORT.md) · [Portable backup and annotations](docs/PORTABLE_BACKUP_AND_ANNOTATIONS.md) · [Sync design](docs/sync-design.md)
- **Developing:** [Build and contribute](CONTRIBUTING.md) · [Architecture](docs/ARCHITECTURE.md) · [MIT license](LICENSE)
