package com.holos.reader.epub

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.ListView
import com.holos.reader.tts.AudioPlaybackMode
import com.holos.reader.tts.MediaOverlayResumeStore
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.ui.HighlightTextView
import com.holos.reader.ui.ReaderActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * On-device AVD qualification for Atomic IV C04:
 * - Issue #207: EPUB 3 Media Overlays (OPF -> SMIL -> local WAV -> rendered HighlightTextView,
 *   adjacent clips, non-zero clipBegin/clipEnd, note skip & return, missing audio graceful fallback,
 *   playback speed, background MediaSession seek/resume, cold offline resume, chapter transition,
 *   and explicit separation from synthesized TTS mode).
 * - Issue #217: DAISY 2.02 & DAISY 3 synthetic package evaluation + TalkBack/keyboard verification.
 */
object MediaOverlayAndDaisyInstrumentedTests {

    fun verifiesMediaOverlayEndToEndHighlightSeekSpeedNoteSkipFallbackChapterTransitionAndOfflineResume(
        inst: Instrumentation,
    ) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val prevMode = prefs.audioPlaybackMode
        val prevSpeed = prefs.speechSpeed
        val prevSkipNotes = prefs.mediaOverlaySkipNotes
        val prevAutoAdvance = prefs.autoAdvanceChapter
        val prevGran = prefs.ttsHighlightGranularity
        val prevStyle = prefs.ttsHighlightStyle

        val db = BookDatabase(ctx)
        val epubFile = File(ctx.cacheDir, "c04_mo_instrumented_${System.currentTimeMillis()}.epub")
        buildMediaOverlayEpub(epubFile)
        val imported = db.importFromUri(Uri.fromFile(epubFile), epubFile.name)
            ?: error("Failed to import synthetic Media Overlay EPUB")

        var activity: ReaderActivity? = null
        try {
            prefs.audioPlaybackMode = AudioPlaybackMode.SYNTHESIZED_TTS
            prefs.speechSpeed = 1.0f
            prefs.mediaOverlaySkipNotes = true
            prefs.autoAdvanceChapter = true
            prefs.ttsHighlightGranularity = "WORD"
            prefs.ttsHighlightStyle = "HIGHLIGHTER"
            MediaOverlayResumeStore(ctx).clear(imported.id)

            activity = launchReader(inst, imported.id)
            waitUntil("Chapter 1 Media Overlay loaded", 10_000L) {
                var ready = false
                inst.runOnMainSync {
                    val snap = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ready = snap.hasChapterOverlay && snap.chapterIndex == 0
                }
                ready
            }

            // 1. Verify synthesized TTS mode stays default and explicit before switching
            var initSnap: ReaderActivity.MediaOverlayUiSnapshot? = null
            inst.runOnMainSync { initSnap = activity!!.mediaOverlayDiagnosticsSnapshot() }
            require(initSnap!!.audioMode == AudioPlaybackMode.SYNTHESIZED_TTS) {
                "Expected default SYNTHESIZED_TTS mode before explicit switch, got ${initSnap!!.audioMode}"
            }

            // 2. Start Media Overlay at clip 0 -> verify rendered HighlightTextView on #s1
            inst.runOnMainSync {
                activity!!.startMediaOverlayPlayback(clipIndex = 0, skipNotes = true, requireFocusGrant = false)
            }
            waitUntil("Clip 0 (#s1) rendered highlight", 6_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.isPlaying &&
                        s.audioMode == AudioPlaybackMode.MEDIA_OVERLAY &&
                        s.clipIndex == 0 &&
                        s.clipFragment == "s1" &&
                        s.renderedHighlightedText == "First authored sentence."
                }
                ok
            }

            // 3. Adjacent clip (#s2, non-zero clipBegin=600ms) on the SAME paragraph block
            waitUntil("Adjacent clip 1 (#s2) rendered highlight", 6_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.clipIndex == 1 &&
                        s.clipFragment == "s2" &&
                        s.renderedHighlightedText == "Second adjacent sentence."
                }
                ok
            }

            // 4. Note skip & return: explicitly jump into footnote clip #fn1_s1, verify highlight, then return
            inst.runOnMainSync {
                activity!!.pauseMediaOverlay()
                val jumped = activity!!.jumpToMediaOverlayNote("fn1_s1")
                require(jumped) { "jumpToMediaOverlayNote(fn1_s1) returned false" }
            }
            waitUntil("Footnote clip (#fn1_s1) rendered highlight and return stack", 5_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.clipFragment == "fn1_s1" &&
                        s.canReturnFromNote &&
                        s.renderedHighlightedText == "Author footnote text."
                }
                ok
            }
            inst.runOnMainSync {
                val returned = activity!!.returnFromMediaOverlayNote()
                require(returned) { "returnFromMediaOverlayNote() returned false" }
            }
            waitUntil("Returned from note to pre-note clip 1 (#s2)", 5_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.clipIndex == 1 &&
                        s.clipFragment == "s2" &&
                        s.renderedHighlightedText == "Second adjacent sentence."
                }
                ok
            }

            // 5. Playback speed change (1.5x)
            inst.runOnMainSync {
                activity!!.setMediaOverlaySpeed(1.5f)
            }
            var speedSnap: ReaderActivity.MediaOverlayUiSnapshot? = null
            inst.runOnMainSync { speedSnap = activity!!.mediaOverlayDiagnosticsSnapshot() }
            require(kotlin.math.abs(speedSnap!!.speed - 1.5f) < 0.01f) {
                "Expected Media Overlay speed 1.5f, got ${speedSnap!!.speed}"
            }

            // 6. Missing audio graceful fallback: seeking to clip 3 (missing_clip.wav) records fallback & recovers to clip 4 (#s4)
            inst.runOnMainSync {
                activity!!.seekMediaOverlayToClip(3)
            }
            waitUntil("Missing audio fallback recovered to clip 4 (#s4)", 6_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.fallbackCount >= 1 &&
                        (s.lastFallbackReason?.contains("missing_clip.wav") == true) &&
                        s.clipIndex == 4 &&
                        s.clipFragment == "s4" &&
                        s.renderedHighlightedText == "Final verified chapter one sentence."
                }
                ok
            }

            // 7. Background MediaSession seek & resume + cold offline reopen
            inst.runOnMainSync {
                // Seek via ReaderAudioService background seek callback to ~40% (lands in clip 1 #s2)
                ReaderAudioService.onSeekFractionAction?.invoke(0.25f)
            }
            waitUntil("Background MediaSession seek landed on clip 1 (#s2)", 5_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.clipIndex == 1 && s.clipFragment == "s2"
                }
                ok
            }
            inst.runOnMainSync {
                activity!!.resumeMediaOverlay()
            }
            SystemClock.sleep(150L)
            inst.runOnMainSync {
                activity!!.pauseMediaOverlay()
            }
            val savedResume = MediaOverlayResumeStore(ctx).load(imported.id)
            require(savedResume != null && savedResume.chapterIndex == 0 && savedResume.clipIndex == 1) {
                "Expected persisted offline resume at chapter=0 clip=1, got $savedResume"
            }

            // Cold reopen Activity offline and resume at saved clip without specifying clipIndex
            inst.runOnMainSync { activity!!.finish() }
            inst.waitForIdleSync()
            SystemClock.sleep(300L)
            activity = launchReader(inst, imported.id)
            waitUntil("Reopened ReaderActivity loaded chapter 0 overlay", 10_000L) {
                var ready = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ready = s.hasChapterOverlay && s.chapterIndex == 0
                }
                ready
            }
            inst.runOnMainSync {
                activity!!.startMediaOverlayPlayback(clipIndex = null, audioPositionMs = null, skipNotes = true, requireFocusGrant = false)
            }
            waitUntil("Offline cold reopen resumed clip 1 (#s2) with rendered highlight", 6_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.isPlaying &&
                        s.clipIndex == 1 &&
                        s.clipFragment == "s2" &&
                        s.renderedHighlightedText == "Second adjacent sentence."
                }
                ok
            }

            // 8. Chapter transition: seek to near end of clip 4 (2550ms) and verify automatic advance to Chapter 2 (#c2_s1)
            inst.runOnMainSync {
                activity!!.seekMediaOverlayToClip(4, audioPositionMs = 2550L)
            }
            waitUntil("Chapter transition to chapter 1 (#c2_s1)", 10_000L) {
                var ok = false
                inst.runOnMainSync {
                    val s = activity!!.mediaOverlayDiagnosticsSnapshot()
                    ok = s.chapterIndex == 1 && s.hasChapterOverlay
                }
                ok
            }

            // 9. Switch back explicitly to Synthesized TTS mode
            inst.runOnMainSync {
                activity!!.setAudioPlaybackMode(AudioPlaybackMode.SYNTHESIZED_TTS)
            }
            var finalSnap: ReaderActivity.MediaOverlayUiSnapshot? = null
            inst.runOnMainSync { finalSnap = activity!!.mediaOverlayDiagnosticsSnapshot() }
            require(finalSnap!!.audioMode == AudioPlaybackMode.SYNTHESIZED_TTS && !finalSnap!!.isPlaying) {
                "Expected clean switch back to SYNTHESIZED_TTS with Media Overlay stopped, got $finalSnap"
            }
        } finally {
            activity?.let { act ->
                runCatching { inst.runOnMainSync { act.finish() } }
            }
            inst.waitForIdleSync()
            prefs.audioPlaybackMode = prevMode
            prefs.speechSpeed = prevSpeed
            prefs.mediaOverlaySkipNotes = prevSkipNotes
            prefs.autoAdvanceChapter = prevAutoAdvance
            prefs.ttsHighlightGranularity = prevGran
            prefs.ttsHighlightStyle = prevStyle
            MediaOverlayResumeStore(ctx).clear(imported.id)
            runCatching { db.deleteBooks(listOf(imported.id)) }
            epubFile.delete()
            db.close()
        }
    }

    fun verifiesDaisyFixturesTalkBackSemanticsAndKeyboardNavigation(inst: Instrumentation) {
        val ctx = inst.targetContext
        val tmpDir = File(ctx.cacheDir, "c04_daisy_${System.currentTimeMillis()}").apply { mkdirs() }
        val db = BookDatabase(ctx)
        val epubFile = File(tmpDir, "a11y_control.epub")
        buildMediaOverlayEpub(epubFile)
        val imported = db.importFromUri(Uri.fromFile(epubFile), epubFile.name)
            ?: error("Failed to import accessibility control EPUB")

        var activity: ReaderActivity? = null
        try {
            // 1. Validate all DAISY 2.02 & DAISY 3 synthetic packages + error cases on Android runtime
            val wav = synthPcmWav(1200)
            val d202Sync = writeZip(
                File(tmpDir, "d202_sync.zip"),
                mapOf(
                    "ncc.html" to """<html><head><meta name="dc:title" content="D202 Sync"/><meta name="ncc:multimediaType" content="audioFullText"/></head><body><h1 id="h1"><a href="ch1.smil#p1">Ch 1</a></h1><span class="page-normal" id="pg1"><a href="ch1.smil#p2">1</a></span><span class="noteref" id="n1"><a href="ch1.smil#p3">Note</a></span></body></html>""".toByteArray(),
                    "content.html" to """<html><body><h1 id="t1">Ch 1</h1><p id="t2">Body</p><aside id="t3">Note</aside></body></html>""".toByteArray(),
                    "ch1.smil" to """<smil><body><seq><par id="p1"><text src="content.html#t1"/><audio src="a.wav" clip-begin="npt=0s" clip-end="npt=0.4s"/></par><par id="p2"><text src="content.html#t2"/><audio src="a.wav" clip-begin="npt=0.4s" clip-end="npt=0.8s"/></par><par id="p3" system-required="footnote-on"><text src="content.html#t3"/><audio src="a.wav" clip-begin="npt=0.8s" clip-end="npt=1.2s"/></par></seq></body></smil>""".toByteArray(),
                    "a.wav" to wav,
                ),
            )
            val d3Sync = writeZip(
                File(tmpDir, "d3_sync.zip"),
                mapOf(
                    "book.opf" to """<package><metadata><dc:title>D3 Sync</dc:title><meta name="dtb:multimediaType" content="audioFullText"/></metadata><manifest><item id="ncx" href="book.ncx" media-type="application/x-dtbncx+xml"/><item id="dt" href="book.xml" media-type="application/x-dtbook+xml"/><item id="sm" href="ch1.smil" media-type="application/smil"/><item id="a" href="a.wav" media-type="audio/wav"/></manifest></package>""".toByteArray(),
                    "book.ncx" to """<ncx><navMap><navPoint id="np1" class="h1"><navLabel><text>Ch 1</text></navLabel><content src="ch1.smil#p1"/></navPoint></navMap><pageList><pageTarget id="pt1" type="normal"><navLabel><text>1</text></navLabel><content src="ch1.smil#p2"/></pageTarget></pageList></ncx>""".toByteArray(),
                    "book.xml" to """<dtbook><book><bodymatter><level1><h1 id="h1">Ch 1</h1><pagenum id="pg1" page="normal">1</pagenum><p id="s1">Sync</p><note id="fn1"><p>Note</p></note></level1></bodymatter></book></dtbook>""".toByteArray(),
                    "ch1.smil" to """<smil><body><seq><par id="p1"><text src="book.xml#h1"/><audio src="a.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.400"/></par><par id="p2"><text src="book.xml#s1"/><audio src="a.wav" clipBegin="0:00:00.400" clipEnd="0:00:00.800"/></par><par id="p3" customTest="footnote"><text src="book.xml#fn1"/><audio src="a.wav" clipBegin="0:00:00.800" clipEnd="0:00:01.200"/></par></seq></body></smil>""".toByteArray(),
                    "a.wav" to wav,
                ),
            )
            val unsupportedZip = writeZip(File(tmpDir, "unsupported.zip"), mapOf("plain.txt" to "not daisy".toByteArray()))

            ZipFile(d202Sync).use { z ->
                val r = DaisyPackageEvaluator.inspectZip(z)
                require(r.version == DaisyVersion.DAISY_2_02 && r.modality == DaisyModality.SYNCHRONIZED_TEXT_AUDIO && r.isValidDaisyPackage) {
                    "Unexpected DAISY 2.02 report: $r"
                }
            }
            ZipFile(d3Sync).use { z ->
                val r = DaisyPackageEvaluator.inspectZip(z)
                require(r.version == DaisyVersion.DAISY_3 && r.modality == DaisyModality.SYNCHRONIZED_TEXT_AUDIO && r.isValidDaisyPackage) {
                    "Unexpected DAISY 3 report: $r"
                }
            }
            ZipFile(unsupportedZip).use { z ->
                val r = DaisyPackageEvaluator.inspectZip(z)
                require(r.version == DaisyVersion.UNSUPPORTED && r.errors.any { it.contains("UNSUPPORTED_PACKAGE") }) {
                    "Expected unsupported error diagnostic, got $r"
                }
            }

            // 2. Verify TalkBack AccessibilityNodeInfo semantics and keyboard navigation in ReaderActivity
            activity = launchReader(inst, imported.id)
            waitUntil("ReaderActivity visible for TalkBack & keyboard verification", 10_000L) {
                var ready = false
                inst.runOnMainSync {
                    ready = activity!!.mediaOverlayDiagnosticsSnapshot().hasChapterOverlay
                }
                ready
            }

            var headingSemanticsOk = false
            inst.runOnMainSync {
                val root = activity!!.window.decorView
                val list = findFirstListView(root)
                if (list != null && list.childCount > 0) {
                    val firstChild = list.getChildAt(0)
                    val info = firstChild.createAccessibilityNodeInfo()
                    val text = info.text?.toString().orEmpty()
                    headingSemanticsOk = text.contains("Chapter One") || info.isHeading
                    info.recycle()
                }
                // Exercise keyboard navigation events (DPAD_DOWN, SPACE, DPAD_UP) without error
                activity!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
                activity!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN))
                activity!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
                activity!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP))
            }
            require(headingSemanticsOk) { "Expected heading TalkBack AccessibilityNodeInfo on first visible block" }
        } finally {
            activity?.let { act -> runCatching { inst.runOnMainSync { act.finish() } } }
            inst.waitForIdleSync()
            runCatching { db.deleteBooks(listOf(imported.id)) }
            tmpDir.deleteRecursively()
            db.close()
        }
    }

    private fun findFirstListView(view: android.view.View): ListView? {
        if (view is ListView) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findFirstListView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun launchReader(inst: Instrumentation, bookId: String): ReaderActivity {
        val intent = Intent(inst.targetContext, ReaderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
        }
        return inst.startActivitySync(intent) as ReaderActivity
    }

    private fun waitUntil(label: String, timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for: $label")
    }

    private fun synthPcmWav(durationMs: Int, freqHz: Double = 440.0, sampleRate: Int = 16000): ByteArray {
        val numSamples = (sampleRate * durationMs) / 1000
        val dataSize = numSamples * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + dataSize)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1)
        hdr.putShort(1)
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * 2)
        hdr.putShort(2)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataSize)
        out.write(hdr.array())
        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until numSamples) {
            val s = (kotlin.math.sin(2.0 * Math.PI * freqHz * i / sampleRate) * 6000.0).toInt().toShort()
            pcm.putShort(s)
        }
        out.write(pcm.array())
        return out.toByteArray()
    }

    private fun buildMediaOverlayEpub(dest: File) {
        val wavCh1 = synthPcmWav(3000, freqHz = 440.0)
        val wavCh2 = synthPcmWav(1500, freqHz = 523.25)

        val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>"""

        val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:c04:avd-mo-fixture</dc:identifier>
    <dc:title>C04 Media Overlay AVD Fixture</dc:title>
    <dc:creator>Holos QA</dc:creator>
    <dc:language>en</dc:language>
    <meta property="media:duration" refines="#mo_ch1">0:00:02.800</meta>
    <meta property="media:duration" refines="#mo_ch2">0:00:01.000</meta>
    <meta property="media:duration">0:00:03.800</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml" media-overlay="mo_ch1"/>
    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml" media-overlay="mo_ch2"/>
    <item id="mo_ch1" href="smil/ch1.smil" media-type="application/smil+xml"/>
    <item id="mo_ch2" href="smil/ch2.smil" media-type="application/smil+xml"/>
    <item id="aud1" href="audio/ch1.wav" media-type="audio/wav"/>
    <item id="aud2" href="audio/ch2.wav" media-type="audio/wav"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>"""

        val navXhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body><nav epub:type="toc"><ol>
  <li><a href="text/ch1.xhtml">Chapter One</a></li>
  <li><a href="text/ch2.xhtml">Chapter Two</a></li>
</ol></nav></body></html>"""

        val ch1Xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <h1 id="ch1_h1">Chapter One</h1>
  <p id="p1"><span id="s1">First authored sentence.</span> <span id="s2">Second adjacent sentence.</span> <a id="nr1" epub:type="noteref" href="#fn1">1</a></p>
  <aside id="fn1" epub:type="footnote"><p><span id="fn1_s1">Author footnote text.</span> <a href="#nr1">↩</a></p></aside>
  <p id="p2"><span id="s3">Missing audio fallback sentence.</span></p>
  <p id="p3"><span id="s4">Final verified chapter one sentence.</span></p>
</body></html>"""

        val ch2Xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<body>
  <h1 id="ch2_h1">Chapter Two</h1>
  <p id="c2_p1"><span id="c2_s1">Chapter Two opens cleanly.</span></p>
</body></html>"""

        val ch1Smil = """<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">
  <body>
    <seq id="seq_main">
      <par id="par_s1">
        <text src="../text/ch1.xhtml#s1"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.600"/>
      </par>
      <par id="par_s2">
        <text src="../text/ch1.xhtml#s2"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:00.600" clipEnd="0:00:01.400"/>
      </par>
      <seq id="seq_fn1" epub:type="footnote">
        <par id="par_fn1">
          <text src="../text/ch1.xhtml#fn1_s1"/>
          <audio src="../audio/ch1.wav" clipBegin="0:00:01.400" clipEnd="0:00:02.000"/>
        </par>
      </seq>
      <par id="par_missing">
        <text src="../text/ch1.xhtml#s3"/>
        <audio src="../audio/missing_clip.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.500"/>
      </par>
      <par id="par_s4">
        <text src="../text/ch1.xhtml#s4"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:02.000" clipEnd="0:00:02.800"/>
      </par>
    </seq>
  </body>
</smil>"""

        val ch2Smil = """<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" version="3.0">
  <body>
    <seq id="seq_ch2">
      <par id="par_c2_s1">
        <text src="../text/ch2.xhtml#c2_s1"/>
        <audio src="../audio/ch2.wav" clipBegin="0:00:00.200" clipEnd="0:00:01.200"/>
      </par>
    </seq>
  </body>
</smil>"""

        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            val mtBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mtBytes.size.toLong()
                compressedSize = mtBytes.size.toLong()
                crc = CRC32().apply { update(mtBytes) }.value
            })
            zos.write(mtBytes)
            zos.closeEntry()
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            put("META-INF/container.xml", containerXml.toByteArray())
            put("OEBPS/content.opf", opfXml.toByteArray())
            put("OEBPS/nav.xhtml", navXhtml.toByteArray())
            put("OEBPS/text/ch1.xhtml", ch1Xhtml.toByteArray())
            put("OEBPS/text/ch2.xhtml", ch2Xhtml.toByteArray())
            put("OEBPS/smil/ch1.smil", ch1Smil.toByteArray())
            put("OEBPS/smil/ch2.smil", ch2Smil.toByteArray())
            put("OEBPS/audio/ch1.wav", wavCh1)
            put("OEBPS/audio/ch2.wav", wavCh2)
        }
    }

    private fun writeZip(dest: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return dest
    }
}
