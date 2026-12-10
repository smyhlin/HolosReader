<div align="center">

# HolosReader

**Fast Android EPUB reader with neural Ukrainian & multilingual TTS — on your phone or your home PC.**

[![Latest Release](https://img.shields.io/github/v/release/smyhlin/HolosReader?display_name=tag&style=flat-square)](https://github.com/smyhlin/HolosReader/releases/latest)
[![Build APK](https://img.shields.io/github/actions/workflow/status/smyhlin/HolosReader/build-apk.yml?branch=main&label=build&style=flat-square)](https://github.com/smyhlin/HolosReader/actions/workflows/build-apk.yml)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%E2%80%9335)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/smyhlin/HolosReader/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

**English** · [Українська](README.uk.md) · [User Guide](docs/USER_GUIDE.md) · [FAQ](docs/FAQ.md) · [Home PC TTS Server](https://github.com/smyhlin/HolosReaderServer)

</div>

HolosReader is a lightweight, zero-bloat EPUB 2 / EPUB 3 reader built for long web novels, light novels, and everyday books. It opens 1,500+ chapter books in milliseconds and reads them aloud with natural neural speech — with zero subscriptions, no cloud lock-in, and no accounts required.

## Two Ways to Run Neural TTS

- **100% Offline on Your Phone:** Run [HolosTTS](https://github.com/patriotyk/HolosTTS) (studio FP32 or fast INT8) or **Supertonic 3** (44.1 kHz) right on Android via ONNX Runtime. No internet needed once a model is downloaded.
- **Offload to Your Home PC ([HolosReaderServer](https://github.com/smyhlin/HolosReaderServer)):** Want studio-grade speech without draining phone battery? Run the companion native C++20 Linux server on your home PC or mini-server. HolosReader discovers it automatically on your local Wi-Fi (or connects over HTTPS), streams live audio, and renders whole chapters into offline audio files you can take on the road.

---

## Inside the App

### Library & Book Import

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/library-grid.webp" alt="Library Grid View" width="260" />
    </td>
    <td valign="top">
      <h4>Cover Grid for Big Libraries</h4>
      <p>Your shelf opens straight to your covers with live search, reading progress, and chapter counts. Even massive web novels with 1,400–6,000+ chapters are indexed once into SQLite and open instantly.</p>
      <p>The mini-player stays pinned at the bottom so you can resume listening from anywhere without reopening the book.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/library-list.webp" alt="Library List View" width="260" />
    </td>
    <td valign="top">
      <h4>Compact List View</h4>
      <p>Prefer details over big covers? Switch to list mode to see full titles, authors, short synopses, chapter counts, and exact progress percentages at a glance.</p>
      <p>Tap <strong>+ Import books</strong> anytime to add new volumes without digging through menus.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/import-sources.webp" alt="Import Sources" width="260" />
    </td>
    <td valign="top">
      <h4>Bring Books From Anywhere</h4>
      <p>Import single <code>.epub</code> files, pull straight from Google Drive, or batch-import an entire folder of books in one go.</p>
      <p>Beyond local files, HolosReader supports <strong>OPDS catalogs</strong>, <strong>web links</strong> (with an article preview before saving), <strong>RSS / Atom / JSON Feed</strong> subscriptions, and creating a book directly from clipboard text.</p>
    </td>
  </tr>
</table>

### Distraction-Free Reading

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/reader-view.webp" alt="Reader View" width="260" />
    </td>
    <td valign="top">
      <h4>Clean Fullscreen Reader</h4>
      <p>Fullscreen by default with rich EPUB formatting (headings, quotes, tables, LitRPG status boxes, illustrations with tap-to-zoom, and 9 reading themes).</p>
      <p>When audio is playing, a 1:1 word marker follows along in real time. At the top or bottom of a chapter, pull gently to switch to the previous or next chapter, or use the quick bar for brightness, page scrubbing, typography, and audio.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/toc-bookmarks.webp" alt="Table of Contents and Bookmarks" width="260" />
    </td>
    <td valign="top">
      <h4>Instant TOC Search &amp; Bookmarks</h4>
      <p>Jump anywhere inside a 1,000-chapter book with instant SQLite chapter search. Your current reading spot is always highlighted, with a quick button to scroll right back to it and a dedicated tab for saved bookmarks.</p>
    </td>
  </tr>
</table>

### Highlights, Dictionaries & Portable Backups

- **Highlights, Notes & Export:** Select any passage to highlight or attach notes, browse all annotations in one dialog, and export to Markdown or W3C Web Annotation JSON.
- **Offline Dictionaries:** Tap any word for instant lookup using bundled or custom imported dictionaries with automatic language fallback.
- **Portable Library Backups (`.holosbackup`):** Export your library, reading progress, bookmarks, highlights, notes, and reading stats (with optional original EPUB files) into a checksum-verified ZIP archive. Restore via **Merge** or **Replace** without losing newer local notes.

- **Opt-In Cross-Device Sync (via [HolosReaderServer](https://github.com/smyhlin/HolosReaderServer)):** Disabled by default (`0` background requests). When enabled, syncs reading progress, bookmarks, and notes across devices with explicit conflict preservation (never silently overwriting edits based on device clock skew).

### Neural Audio Player & Voices

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/audio-player.webp" alt="Audio Player" width="260" />
    </td>
    <td valign="top">
      <h4>Lyrics-Style Audio Sheet</h4>
      <p>Focus on the currently spoken paragraph with dimmed context lines underneath, live time scrubbing, <strong>AUTO</strong> chapter advance, <strong>A–B</strong> repeat loops, playback speed control, and a 14-preset sleep timer.</p>
      <p>Tap <strong>Offline chapter audio</strong> to render and cache the chapter locally (using either your phone or your home PC via <a href="https://github.com/smyhlin/HolosReaderServer">HolosReaderServer</a>) for zero-battery replay later.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/tts-models.webp" alt="TTS Model Selector" width="260" />
    </td>
    <td valign="top">
      <h4>Pick the Engine That Fits Your Phone</h4>
      <p>HolosReader checks your CPU, RAM, and GPU and recommends the best match automatically:</p>
      <ul>
        <li><strong>HolosTTS FP32 (Studio)</strong> — full-precision Ukrainian neural speech, 27 voices, cleanest intonation.</li>
        <li><strong>Supertonic 3 (44.1 kHz)</strong> — crisp multilingual flow-matching model with 10 expressive voices.</li>
        <li><strong>HolosTTS INT8 (Fast)</strong> — lighter ~320 MB quantized model for better battery life and older chips.</li>
      </ul>
      <p>Models download in the background and can be switched or combined anytime.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/adaptive-voices.webp" alt="Adaptive Voices" width="260" />
    </td>
    <td valign="top">
      <h4>Role-Based Adaptive Voices &amp; Voice Cloning</h4>
      <p>Give your books a full-cast feel automatically: assign separate voices to the <strong>Narrator</strong>, <strong><code>[System]</code></strong> notifications, and <strong><code>— / «»</code> Dialogues</strong> — and even mix Holos FP32 and Supertonic 3 voices in the same chapter.</p>
      <p>Filter by all, female, or male voices, preview before picking, or tap <strong>Add custom voice from WAV</strong> to clone any voice from a short clean audio clip.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/onnx-addons-highlight.webp" alt="ONNX Add-ons and TTS Highlighting" width="260" />
    </td>
    <td valign="top">
      <h4>Optional ONNX Add-ons &amp; Highlighting</h4>
      <p>Fine-tune how speech sounds and looks on the page:</p>
      <ul>
        <li><strong>FlashSR 48 kHz Upscaler</strong> — upgrades 24 kHz Holos audio to crisp 48 kHz.</li>
        <li><strong>Dynamic Emotions</strong> — adjusts pacing and pauses based on paragraph mood.</li>
        <li><strong>Contextual Stress (Homographs)</strong> — resolves Ukrainian words whose meaning depends on stress.</li>
        <li><strong>TTS Highlighting</strong> — choose word-by-word (1:1), sentence, or paragraph highlight, style, and marker color.</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/custom-stress.webp" alt="Custom Stress Dictionary" width="260" />
    </td>
    <td valign="top">
      <h4>Custom Stress &amp; Fantasy Name Dictionary</h4>
      <p>Out of the box, HolosReader ships with a 2.88M-form Ukrainian stress dictionary and a neural accentor. Whenever a book introduces an unusual fantasy name, skill, or term, drop a simple rule in your custom dictionary:</p>
      <ul>
        <li>Add <code>+</code> after the stressed vowel (e.g., <code>Ка+ел</code>, <code>За+мок</code>).</li>
        <li>Or map a full phrase replacement (e.g., <code>Сяо Янь=Ся+о Янь</code>).</li>
      </ul>
      <p>Test any sentence right inside the editor with live stress marks, IPA phonemes, and audio playback.</p>
    </td>
  </tr>
</table>

---

## Running TTS on Your Home PC

If you have a Linux PC, home server, or mini-PC on your network, you can pair HolosReader with **[HolosReaderServer](https://github.com/smyhlin/HolosReaderServer)** — a native C++20 + ONNX Runtime server (no Python stack required):

- Runs **HolosTTS** (FP32 streaming, 24 kHz) and **Supertonic 3** (44.1 kHz) on desktop hardware, plus optional private custom voices.
- Connects automatically on your home Wi-Fi via DNS-SD, or remotely over HTTPS.
- Streams real-time audio (with Opus / Data Saver support) directly to your phone, pre-renders chapters via **Offline chapter audio**, and optionally hosts **Reading Sync**.

---

## Download & Install

Grab the latest APK from **[GitHub Releases](https://github.com/smyhlin/HolosReader/releases/latest)** (Android 10+ / API 29–35):

- **`HolosReader-v6.0.1-arm64-v8a.apk`** (~40 MB) — recommended for almost all modern 64-bit Android phones.
- **`HolosReader-v6.0.1-universal.apk`** (~141 MB) — includes all ABIs (ARM64, ARMv7, x86_64) for older devices or emulators.

Verify checksums against `SHA256SUMS` on the release page. Future updates can be pulled directly inside the app via **About → Check for updates** without logging in.

---

## Documentation & Building From Source

- [User Guide (EN)](docs/USER_GUIDE.md) · [Посібник користувача (UK)](docs/USER_GUIDE.uk.md)
- [FAQ (EN)](docs/FAQ.md) · [Часті запитання (UK)](docs/FAQ.uk.md)
- [ONNX Models & Add-ons](docs/ONNX_MODELS_AND_ADDONS.md) · [Web & Feed Import](docs/WEB_IMPORT.md) · [Sync Design](docs/sync-design.md) · [Portable Backup & Annotations](docs/PORTABLE_BACKUP_AND_ANNOTATIONS.md) · [Architecture](docs/ARCHITECTURE.md)
- [Contributing](CONTRIBUTING.md) · [MIT License](LICENSE)

```bash
git clone https://github.com/smyhlin/HolosReader.git
cd HolosReader
./gradlew assembleDebug
```
