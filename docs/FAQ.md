# HolosReader: FAQ and troubleshooting

**English** · [Українська](FAQ.uk.md) · [User guide](USER_GUIDE.md) · [README](../README.md)

## Android won't install the APK or update

Use Android 10 or later and the APK for your architecture; use the universal APK if you are unsure. Verify the exact release's `SHA256SUMS` first. Check free storage and allow installations from the app that opened the APK. A debug build or a differently signed APK cannot update the official release in place; Android also rejects a downgrade when its installed version code is higher. Keep the working installation until you've exported and checked a [portable backup](USER_GUIDE.md#back-up-and-move-your-library) and saved any originals or audio you need separately. Uninstalling can erase app data.

## A book, web page or OPDS link won't open

- Try a fresh copy of a supported, DRM-free file. EPUBs with complex publisher CSS, fixed layout or vertical writing may be shown as simplified horizontal reflow rather than the original layout. Renaming a PDF, Kindle book or `.lcpl` license to `.epub` won't make it readable. See [supported formats](USER_GUIDE.md#import-books-and-audiobooks).
- If TXT characters are garbled, use the encoding choice in its import preview if offered, or resave the text as UTF-8. For local HTML with relative illustrations, import the folder that contains both the HTML and its images. Web imports accept static HTTPS text, not sign-in pages, script-only content or arbitrary multi-page crawls.
- For OPDS, use the catalog feed URL rather than the site's home page. Reader accepts direct EPUB downloads over HTTPS and Basic sign-in when required. No OAuth/login-page flow, DRM purchases or loans. If an edition or a catalog page expires, go back, refresh and select it again. Keep an existing download until you've opened the new edition.
- For an audiobook, try a DRM-free M4B/M4A or MP3 with a codec Android can decode. An archive with a manifest needs playable tracks bundled inside; standalone online manifests don't qualify. The importer caps audio per file or aggregate archive audio at 512 MiB and processes at most 1,000 tracks. Split a larger book into parts before importing.

## Narration is slow, silent or won't start

First try **HolosTTS INT8** locally with a built-in voice, one paragraph of text and no add-ons. If it plays, add your preferred model, voice and options back one at a time. Don't expect images, decorative separators or every embedded note to be spoken. Check Android's media volume, Bluetooth output and media notification. If playback or a transfer stops only when the screen locks, check Android's battery restrictions for HolosReader and allow media/transfer notifications as appropriate.

If a download was interrupted or the files are suspect, use **Reading Settings → Audio → Downloads & Model Integrity → Verify / Repair Models & Add-ons** while on device. Use the repair action for files the app marks as missing or damaged instead of clearing the entire model directory. Free space and a stable connection help larger downloads. For an active remote connection, use **Check Server Models** instead; repairing a phone download cannot repair a server model.

## Why does the highlight follow a passage rather than every word?

**Word (1:1 animation)** is the menu label, not a claim of verified word alignment. The app may estimate position without timing data. Compatible server Holos profiles can provide timed spans, which can contain several words; block-only sources can highlight the paragraph instead. A missing or unusable timing sidecar is not proof that audio was lost. For consistent visual behavior, select **Paragraph only** under **Reading Settings → Audio → TTS Highlighting**. Publisher audio follows the EPUB's own clip anchors where available.

## How do I correct a name or import a custom voice?

In **Stress Dictionary**, put `+` **after** the vowel you mean to stress (`за+мок` for castle, `замо+к` for lock). Preview a sentence and save. For ambiguity in context, try **Contextual Stress**, then use your own rule for an important name or phrase it still gets wrong. After changing pronunciation, save the chapter again if you want the new wording in offline audio.

For a custom Holos voice, install **On-Device Voice Cloner** and use an uncompressed, 16-bit PCM WAV (mono or stereo, preferably 5–15 seconds of clean speech). The WAV input is bounded to 16 MiB. Renaming an MP3 or M4A is not conversion. Use recordings with permission. Existing Holos voice vectors may be imported as `.pt`, compatible float32 `.npy` or raw 1,024-byte `.bin`; they are not Supertonic styles.

## How can I make sure a chapter will play offline?

Wait for **Offline Chapter Audio** to report ready. Before leaving, disconnect from the network and play or seek in that chapter. If the saved voice/profile differs from your current one, use **Play previous download** (or **Play legacy download**) when shown. It replays the local copy, not your newly selected voice, and does not require a live server. If no matching or previous audio is offered, reconnect and save again, or explicitly switch to a model installed on your phone. An interrupted render does not count as a saved chapter.

Pruning stale audio can remove previous versions. Use **Offline Audio Storage by Book** to remove a cache without deleting the book. For a file you can keep outside the app, use **Export Narration (M4B)** once the required chapters have matching verified audio.

## The server connects but Play or Save doesn't work

| What you see | What to do |
| --- | --- |
| Test fails | Use the HTTPS **origin** and the matching, trusted certificate; use a separate token field, not a token in the URL. Confirm the phone can reach the server over its Wi-Fi/VPN. LAN discovery is optional and finding an address does not authorize it. |
| Play has no compatible voice or option | Check **Check Server Models**, test the connection again and reselect a compatible voice/role plan. If an opt-in (such as FlashSR, Dynamic Emotions, stress or narration controls) is unavailable, turn it off explicitly or ask your operator to enable its supported profile. |
| Data saver can't use Opus | For live playback on a metered network, choose **Use PCM once** only if you accept the data use. PCM chapter downloads can be blocked in this mode; switch to an unmetered network or change the quality policy. If an Opus stream disconnects, retry; it doesn't automatically become PCM mid-stream. |
| Play works but Save Audio fails | Check that authenticated offline rendering is enabled and the server supports **Save Audio** for your voice and options as well as **Play**. Prepared-block Dynamic Emotions can conflict with narration controls; turn off one or choose a compatible profile. Allow the download to finish and make sure the phone has free space. An earlier verified download, if available, is separate from the failed render. |

For remote trouble you can select **Use on-device narration** and choose an installed local model. Reader does not silently replace an explicitly selected remote profile. See [server setup](USER_GUIDE.md#optional-your-own-server) and [server operations](https://github.com/smyhlin/HolosReaderServer/blob/main/docs/operations.md).

## My restore is missing a book file or shows duplicate notes

A backup can restore library records without the original files. Open the detached title and reattach the matching book. In **Merge**, matching notes keep newer local changes; divergent notes with the same timestamp can both be preserved. Older v1 archives lack sync identities, so a restored note can be separate from its synced counterpart. Review before deleting either copy. **Replace** restores the backup in place of the current library; use it only after making a separate backup. Neither mode recovers generated audio, voice models, vocabulary reviews or authored glossary facts from an archive that excludes them.

## Why didn't my reading position or notes sync?

Check that both devices use the intended verified server and the same owner account, that **Enable reading sync** has been used on each, and that both have a copy of the book. The same EPUB edition works best. Use **Sync now**; a revised edition may have moved or removed the passage so Reader cannot safely match it. Positions do not silently move backward, and simultaneous edits/deletions need review. Choose the position or version you intend to keep instead of changing your clock. If writes are blocked after a server restore, use **Recover reading sync** and review any unsent changes. Devices can keep reading and editing locally without the server.

## What leaves my device?

- **Local reading, installed TTS and on-device voice enrollment** don't require sending books, audio samples or pronunciations to a service. No HolosReader account is needed. Android's own backup or device transfer is separate from a portable app backup; review your system settings if you use it.
- **Downloads and imports** contact their hosts: GitHub for update checks (including automatic checks from the library), model hosts for chosen downloads, and the catalog/feed/site you open. A private OPDS catalog may need its own credentials. Don't share a backup or export without checking its contents; it can contain notes, excerpts or a copy of the book.
- **Optional remote narration** sends the passages needed for synthesis to the server you approved. **Reading Sync** is a separate opt-in that can send excerpts, note text, book identifiers and positions, not the EPUB itself. **Server dictionary/translation** is another opt-in and may involve an external provider only when you permit that route and it is supported. Disabling one feature does not turn off the others. Use HTTPS, keep server tokens private and ask your operator about server-side retention before sending sensitive text.

When reporting a problem, include the app version, Android version, how you imported the book or the selected narration profile, and the exact error. Use a synthetic example instead of a private book, token, private server address or voice sample.
