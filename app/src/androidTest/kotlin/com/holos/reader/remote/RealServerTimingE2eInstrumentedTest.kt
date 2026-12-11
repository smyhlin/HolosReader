package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Intent
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import com.holos.reader.epub.BlockType
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.PlaybackTimingResolver
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TimingCapability
import com.holos.reader.tts.TimingGranularity
import com.holos.reader.tts.TimingSource
import com.holos.reader.tts.TtsPlaybackController
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.HighlightTextView
import com.holos.reader.ui.ReaderActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Joined real-server end-to-end instrumentation test for Reader #222 / Server #30 (Atomic IV C14):
 *
 * 1. `save`: Configures Reader's normal remote server settings against a real `HolosReaderServer`
 *    HTTPS endpoint, opens a synthetic Ukrainian EPUB in `ReaderActivity`, triggers Save through
 *    the normal Audio Sheet UI (`RemoteSaveService` -> `ReaderChapterRender` -> `ReaderApiV1`),
 *    and records exact hashes, generation, sample rate, WAV frames, and projected timing ranges.
 * 2. `offline_reopen`: Run in a fresh process AFTER the real server is stopped. Cold-reopens the
 *    book in `ReaderActivity`, seeks directly to Block 1 (skipping Block 0 without preplaying),
 *    and records positive monotonic `AudioTrack` playback head progression, cache lookup,
 *    `TimingSource.VALIDATED_SENTENCE`, and visible `HighlightTextView` transitions across both
 *    sentences of Block 1 and into Block 2.
 * 3. `fallback_cancel`: Exercises absent, stale/wrong-generation, corrupt/invalid, wrong-recipe
 *    fallbacks and cancellation while publishing (confirming no partial file is consumed).
 */
internal object RealServerTimingE2eInstrumentedTest {
    private const val TAG = "C14RealTimingE2E"
    private const val FIXTURE_SPEED = 1.0f

    const val BLOCK0_TEXT = "Вступний абзац перед початком розділу."
    const val BLOCK1_S1 = "Крок за кроком, крок у тихий сад."
    const val BLOCK1_S2 = "Сві\u0301тло ліхтаря веде нас додому!"
    const val BLOCK1_TEXT = "$BLOCK1_S1 $BLOCK1_S2"
    const val BLOCK2_S1 = "Другий абзац починається спокійно."
    const val BLOCK2_S2 = "Да\u0301лі тиша огортає старий будинок."
    const val BLOCK2_TEXT = "$BLOCK2_S1 $BLOCK2_S2"

    fun runSavePhase(
        instrumentation: Instrumentation,
        originUrl: String,
        token: String,
        expectFlashSr: Boolean,
        tag: String,
    ) {
        val target = instrumentation.targetContext
        val savedReaderPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "holos_reader_prefs")
        val savedServerPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "reader_server")
        val db = BookDatabase(target)
        val epubFile = File(target.filesDir, "c14_fixture_$tag.epub")
        var importedBookId: String? = null
        var activity: ReaderActivity? = null
        try {
            val prefs = ReaderPreferences(target)
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.speechSpeed = FIXTURE_SPEED
            prefs.ttsHighlightGranularity = "WORD"
            prefs.ttsHighlightStyle = "BACKGROUND"
            prefs.fontSizeSp = 17f

            val origin = ReaderOrigin.parse(originUrl)
            val settings = ReaderServerSettings(target)
            val api = ReaderApiV1(origin, token, target)
            val caps = api.discover()
            val endpoint = ReaderServerSettings.Endpoint(origin, token, confirmedPlainLan = false)
            check(settings.saveTested(endpoint, caps, settings.configured())) { "saveTested failed" }
            check(settings.enableNarration(endpoint)) { "enableNarration failed" }
            val chosenFlash = if (expectFlashSr) {
                val flash = checkNotNull(caps.flashSr) { "Server did not advertise FlashSR 48 kHz profile" }
                check(settings.setFlashSr(endpoint, flash)) { "setFlashSr failed" }
                flash
            } else {
                settings.setFlashSr(endpoint, null)
                null
            }

            writeUkrainianFixtureEpub(epubFile, "C14 Timing Fixture ($tag)")
            val book = checkNotNull(db.importFromUri(Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import synthetic Ukrainian EPUB"
            }
            importedBookId = book.id

            // Clear only this fixture book's offline cache files; never touch unrelated saved downloads.
            val offlineDir = TtsPlaybackController.offlineDir(target)
            offlineDir.listFiles { f -> f.name.startsWith("${book.id}_") }?.forEach { it.delete() }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val startedActivity = instrumentation.startActivitySync(intent) as ReaderActivity
            activity = startedActivity
            waitUntil(12_000L, { "waiting for ReaderActivity blocks" }) {
                var ready = false
                onMain(instrumentation) {
                    val list = startedActivity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ready = (list?.adapter?.count ?: 0) >= 3 && list?.childCount ?: 0 >= 2
                }
                ready
            }

            // Drive normal Save UI: open Audio Sheet and click the Save Offline row.
            onMain(instrumentation) {
                val openMethod = ReaderActivity::class.java.getDeclaredMethod("openAudioSheet")
                openMethod.isAccessible = true
                openMethod.invoke(startedActivity)
            }
            waitUntil(8_000L, { "waiting for AudioSheet offline row" }) {
                var clicked = false
                onMain(instrumentation) {
                    val audioSheetField = ReaderActivity::class.java.getDeclaredField("audioSheet")
                    audioSheetField.isAccessible = true
                    val audioSheet = audioSheetField.get(startedActivity)
                    val subTvField = audioSheet.javaClass.getDeclaredField("offlineSubTv")
                    subTvField.isAccessible = true
                    val subTv = subTvField.get(audioSheet) as? TextView
                    val row = subTv?.parent?.parent as? View ?: subTv?.parent as? View
                    if (row != null && row.hasOnClickListeners()) {
                        row.performClick()
                        clicked = true
                    } else {
                        // Walk up to find the clickable row containing offlineSubTv.
                        var cur: View? = subTv
                        while (cur != null && !cur.hasOnClickListeners()) {
                            cur = cur.parent as? View
                        }
                        if (cur != null) {
                            cur.performClick()
                            clicked = true
                        }
                    }
                }
                clicked
            }

            // Wait for RemoteSaveService to finish SUCCEEDED.
            val saveDeadline = SystemClock.uptimeMillis() + 180_000L
            var terminal: RemoteSaveStatus? = null
            while (SystemClock.uptimeMillis() < saveDeadline) {
                val st = RemoteSaveService.status
                if (st != null && !st.running && st.terminal != null) {
                    terminal = st
                    break
                }
                SystemClock.sleep(250L)
            }
            check(terminal != null && terminal.terminal == RemoteSaveTerminal.SUCCEEDED) {
                "RemoteSaveService did not succeed: status=$terminal"
            }

            val blocks = listOf(
                ReaderBlock(0, BlockType.PARAGRAPH, BLOCK0_TEXT),
                ReaderBlock(1, BlockType.PARAGRAPH, BLOCK1_TEXT),
                ReaderBlock(2, BlockType.PARAGRAPH, BLOCK2_TEXT),
            )
            val cache = ReaderChapterCache(
                offlineDir,
                book.id,
                0,
                origin,
                FIXTURE_SPEED,
                blocks,
                adaptivePlan = null,
                flashSr = chosenFlash,
            )
            val publishedWav = checkNotNull(cache.find()) { "Saved WAV not found via ReaderChapterCache.find()" }
            val validated = checkNotNull(OfflineAudioCache.validate(publishedWav, listOf(0, 1, 2))) {
                "Saved WAV failed OfflineAudioCache.validate()"
            }
            val expectedRate = if (expectFlashSr) READER_FLASH_SR_RATE else 24000
            check(validated.sampleRate == expectedRate) {
                "Expected sampleRate=$expectedRate, got ${validated.sampleRate}"
            }
            val generation = checkNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(publishedWav)) {
                "Failed to extract 40-hex generation from ${publishedWav.name}"
            }
            val sidecarFile = OfflineAudioCache.timingSidecarFileFor(publishedWav)
            check(sidecarFile.isFile) { "Saved timing sidecar missing at ${sidecarFile.name}" }
            val timing = checkNotNull(OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, generation)) {
                "Saved timing sidecar failed validation"
            }
            check(timing.textUnits == TimingCapability.TEXT_UNITS_UTF16_ORIGINAL) {
                "Expected utf16_original after Save projection, got ${timing.textUnits}"
            }
            val b1Track = checkNotNull(timing.blocksById[1])
            val b2Track = checkNotNull(timing.blocksById[2])
            check(b1Track.granularity == TimingGranularity.SENTENCE && b1Track.spans.size >= 2) {
                "Expected >=2 sentence spans for block 1, got ${b1Track.granularity} / ${b1Track.spans.size}"
            }
            check(b2Track.granularity == TimingGranularity.SENTENCE && b2Track.spans.size >= 2) {
                "Expected >=2 sentence spans for block 2, got ${b2Track.granularity} / ${b2Track.spans.size}"
            }

            val wavSha = sha256File(publishedWav)
            val idxFile = OfflineAudioCache.indexFileFor(publishedWav)
            val readyFile = OfflineAudioCache.readyFileFor(publishedWav)
            val savedSidecarText = sidecarFile.readText(Charsets.UTF_8)
            val savedSidecarSha = sha256Bytes(savedSidecarText.toByteArray(Charsets.UTF_8))

            val receipt = JSONObject().apply {
                put("tag", tag)
                put("bookId", book.id)
                put("chapterIndex", 0)
                put("origin", origin.address)
                put("expectFlashSr", expectFlashSr)
                put("profileRecipe", if (expectFlashSr) caps.flashSr?.offlineRecipe else caps.offline?.voice?.recipe)
                put("sampleRate", validated.sampleRate)
                put("totalSamples", validated.totalSamples)
                put("wavFile", publishedWav.name)
                put("wavBytes", publishedWav.length())
                put("wavSha256", wavSha)
                put("idxText", idxFile.readText(Charsets.UTF_8))
                put("readyText", readyFile.readText(Charsets.UTF_8))
                put("generation", generation)
                put("savedSidecarFile", sidecarFile.name)
                put("savedSidecarSha256", savedSidecarSha)
                put("savedSidecarJson", JSONObject(savedSidecarText))
                put("advertisedOfflineTiming", JSONObject().apply {
                    val t = if (expectFlashSr) caps.flashSrOfflineVoice?.timing else caps.offline?.voice?.timing
                    put("version", t?.version)
                    put("granularity", t?.granularity?.wireName)
                    put("coordinateSpace", t?.coordinateSpace)
                    put("textUnits", t?.textUnits)
                    put("sidecar", t?.sidecar)
                })
                put("advertisedLiveTiming", JSONObject().apply {
                    val t = if (expectFlashSr) caps.flashSrLiveVoice?.timing else caps.live.timing
                    put("version", t?.version)
                    put("granularity", t?.granularity?.wireName)
                    put("coordinateSpace", t?.coordinateSpace)
                    put("textUnits", t?.textUnits)
                    put("sidecar", t?.sidecar)
                })
            }
            val outFile = File(target.filesDir, "c14_save_receipt_$tag.json")
            outFile.writeText(receipt.toString(2), Charsets.UTF_8)
            Log.i(TAG, "SAVE_OK tag=$tag wav=${publishedWav.name} sha=$wavSha rate=${validated.sampleRate} gen=$generation")
        } catch (t: Throwable) {
            // Roll back all staged mutations if save fails; on success, leave staged state for offline_reopen.
            runCatching { savedServerPrefs.restore() }
            runCatching { savedReaderPrefs.restore() }
            importedBookId?.let { id -> runCatching { db.deleteBooks(listOf(id)) } }
            runCatching { epubFile.delete() }
            throw t
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            runCatching { db.close() }
        }
    }

    /**
     * Live Play end-to-end verification against a real `HolosReaderServer` (Atomic V D10):
     * - Verifies `/v1/capabilities` advertises `live.timing.granularity == sentence` and `wireFormat == "framed-v1"`.
     * - Starts Live Play (no offline cache) directly at Block 1 (late seek, skipping Block 0),
     *   using either PCM16 (`HIGH_QUALITY`) or Ogg Opus (`DATA_SAVER`), at 24 kHz or 48 kHz FlashSR.
     * - Verifies monotonic `AudioTrack` head progression, `TimingSource.VALIDATED_SENTENCE`, and exact
     *   visible `HighlightTextView` sentence transitions in order across Block 1 and Block 2.
     */
    fun runLivePlayPhase(
        instrumentation: Instrumentation,
        originUrl: String,
        token: String,
        expectFlashSr: Boolean,
        useOpus: Boolean,
        tag: String,
    ) {
        val target = instrumentation.targetContext
        val savedReaderPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "holos_reader_prefs")
        val savedServerPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "reader_server")
        val db = BookDatabase(target)
        val epubFile = File(target.filesDir, "d10_live_fixture_$tag.epub")
        var importedBookId: String? = null
        var activity: ReaderActivity? = null
        try {
            val prefs = ReaderPreferences(target)
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.speechSpeed = FIXTURE_SPEED
            prefs.ttsHighlightGranularity = "WORD"
            prefs.ttsHighlightStyle = "BACKGROUND"
            prefs.fontSizeSp = 17f

            val origin = ReaderOrigin.parse(originUrl)
            val settings = ReaderServerSettings(target)
            val api = ReaderApiV1(origin, token, target)
            val caps = api.discover()
            val liveVoice = if (expectFlashSr) checkNotNull(caps.flashSrLiveVoice) { "Server did not advertise FlashSR live voice" } else caps.live
            check(liveVoice.timing.granularity == TimingGranularity.SENTENCE) {
                "Expected live.timing.granularity == sentence, got ${liveVoice.timing.granularity}"
            }
            check(liveVoice.timing.wireFormat == TimingCapability.LIVE_WIRE_FORMAT_FRAMED_V1) {
                "Expected live.timing.wireFormat == framed-v1, got ${liveVoice.timing.wireFormat}"
            }

            val endpoint = ReaderServerSettings.Endpoint(origin, token, confirmedPlainLan = false)
            check(settings.saveTested(endpoint, caps, settings.configured())) { "saveTested failed" }
            check(settings.enableNarration(endpoint)) { "enableNarration failed" }
            settings.setLiveTransportPolicy(if (useOpus) LiveTransportPolicy.DATA_SAVER else LiveTransportPolicy.HIGH_QUALITY)
            if (expectFlashSr) {
                val flash = checkNotNull(caps.flashSr) { "Server did not advertise FlashSR 48 kHz profile" }
                check(settings.setFlashSr(endpoint, flash)) { "setFlashSr failed" }
            } else {
                settings.setFlashSr(endpoint, null)
            }

            writeUkrainianFixtureEpub(epubFile, "D10 Live Timing Fixture ($tag)")
            val book = checkNotNull(db.importFromUri(Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import synthetic Ukrainian EPUB"
            }
            importedBookId = book.id

            // Clear only this fixture book's offline cache files so Live Play streams directly from the server
            // without touching any unrelated pre-existing saved downloads.
            val offlineDir = TtsPlaybackController.offlineDir(target)
            offlineDir.listFiles { f -> f.name.startsWith("${book.id}_") }?.forEach { it.delete() }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val startedActivity = instrumentation.startActivitySync(intent) as ReaderActivity
            activity = startedActivity
            waitUntil(12_000L, { "waiting for ReaderActivity blocks" }) {
                var ready = false
                onMain(instrumentation) {
                    val list = startedActivity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ready = (list?.adapter?.count ?: 0) >= 3 && (list?.childCount ?: 0) >= 3
                }
                ready
            }

            val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            val controller = controllerField.get(startedActivity) as TtsPlaybackController

            // Late seek directly to Block 1 (skipping Block 0).
            onMain(instrumentation) {
                val startMethod = ReaderActivity::class.java.getDeclaredMethod(
                    "startPlaybackAt",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
                startMethod.isAccessible = true
                startMethod.invoke(startedActivity, 1, false)
            }

            val samples = JSONArray()
            val observedHighlights = ArrayList<String>()
            val observedBlocks = LinkedHashSet<Int>()
            val observedSources = LinkedHashSet<String>()
            var maxHeadFrames = 0L
            var prevHeadFrames = 0L
            var monotonicIncreases = 0
            var lastKey = ""

            val deadline = SystemClock.uptimeMillis() + 45_000L
            while (SystemClock.uptimeMillis() < deadline) {
                var snapshot: JSONObject? = null
                var finished = false
                onMain(instrumentation) {
                    val head = controller.consumedFrames
                    val blk = controller.currentBlockIndex
                    val src = controller.activeTimingSource.wireName
                    val list = startedActivity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    val first = list?.firstVisiblePosition ?: 0
                    var visibleRange: IntRange? = null
                    var visibleText: String? = null
                    var paraHighlighted = false
                    if (list != null && blk >= first && blk < first + list.childCount) {
                        val tv = list.getChildAt(blk - first) as? HighlightTextView
                        if (tv != null) {
                            paraHighlighted = tv.isParagraphHighlighted()
                            visibleRange = tv.currentWordHighlightRange()
                            val full = tv.text?.toString().orEmpty()
                            if (visibleRange != null && visibleRange.last < full.length) {
                                visibleText = full.substring(visibleRange.first, visibleRange.last + 1)
                            }
                        }
                    }
                    if (head > maxHeadFrames) maxHeadFrames = head
                    if (head > prevHeadFrames) {
                        monotonicIncreases++
                        prevHeadFrames = head
                    }
                    if (blk >= 0) observedBlocks.add(blk)
                    if (head > 0L) observedSources.add(src)
                    if (visibleText != null) {
                        val entry = "$blk:$visibleText"
                        if (observedHighlights.lastOrNull() != entry) observedHighlights.add(entry)
                    }

                    val key = "$blk|${visibleRange?.first ?: -1}..${visibleRange?.last ?: -1}|$src|$paraHighlighted"
                    if (key != lastKey && (head > 0L || visibleText != null)) {
                        lastKey = key
                        snapshot = JSONObject().apply {
                            put("uptimeMs", SystemClock.uptimeMillis())
                            put("audioTrackHeadFrames", head)
                            put("blockIndex", blk)
                            put("timingSource", src)
                            put("paragraphHighlighted", paraHighlighted)
                            put("wordStart", visibleRange?.first ?: -1)
                            put("wordEnd", visibleRange?.let { it.last + 1 } ?: -1)
                            put("visibleHighlightedText", visibleText ?: JSONObject.NULL)
                        }
                    }
                    if (!controller.isPlaying && maxHeadFrames > 0L && observedBlocks.contains(2)) {
                        finished = true
                    }
                }
                snapshot?.let { samples.put(it) }
                if (finished) break
                SystemClock.sleep(25L)
            }

            check(maxHeadFrames > 0L && monotonicIncreases >= 10) {
                "Expected monotonic AudioTrack head progression during Live Play, got max=$maxHeadFrames inc=$monotonicIncreases"
            }
            check(observedSources.contains(TimingSource.VALIDATED_SENTENCE.wireName)) {
                "Expected TimingSource.VALIDATED_SENTENCE during Live Play, observed=$observedSources"
            }
            check(observedBlocks.contains(1) && observedBlocks.contains(2) && !observedBlocks.contains(0)) {
                "Expected late seek to skip Block 0 and play Blocks 1 & 2, observed=$observedBlocks"
            }
            val expectedOrder = listOf(
                "1:$BLOCK1_S1",
                "1:$BLOCK1_S2",
                "2:$BLOCK2_S1",
                "2:$BLOCK2_S2",
            )
            var cursor = 0
            for (h in observedHighlights) {
                if (cursor < expectedOrder.size && h == expectedOrder[cursor]) cursor++
            }
            check(cursor == expectedOrder.size) {
                "Expected ordered live sentence highlights $expectedOrder, observed=$observedHighlights"
            }

            val trace = JSONObject().apply {
                put("tag", tag)
                put("mode", "live_play")
                put("expectFlashSr", expectFlashSr)
                put("useOpus", useOpus)
                put("sampleRate", liveVoice.sampleRate)
                put("advertisedGranularity", liveVoice.timing.granularity.wireName)
                put("advertisedWireFormat", liveVoice.timing.wireFormat)
                put("maxAudioTrackHeadFrames", maxHeadFrames)
                put("monotonicIncreases", monotonicIncreases)
                put("observedBlocks", JSONArray(observedBlocks.toList()))
                put("observedTimingSources", JSONArray(observedSources.toList()))
                put("observedHighlights", JSONArray(observedHighlights))
                put("transitions", samples)
            }
            File(target.filesDir, "d10_live_trace_$tag.json").writeText(trace.toString(2), Charsets.UTF_8)
            Log.i(TAG, "LIVE_PLAY_OK tag=$tag maxHead=$maxHeadFrames inc=$monotonicIncreases highlights=${observedHighlights.size}")
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            runCatching { savedServerPrefs.restore() }
            runCatching { savedReaderPrefs.restore() }
            importedBookId?.let { id -> runCatching { db.deleteBooks(listOf(id)) } }
            runCatching { epubFile.delete() }
            runCatching { db.close() }
        }
    }

    fun runOfflineReopenPhase(
        instrumentation: Instrumentation,
        tag: String,
        expectSampleRate: Int,
    ) {
        val target = instrumentation.targetContext
        val receiptFile = File(target.filesDir, "c14_save_receipt_$tag.json")
        check(receiptFile.isFile) { "Missing save receipt ${receiptFile.name}" }
        val receipt = JSONObject(receiptFile.readText(Charsets.UTF_8))
        val bookId = receipt.getString("bookId")
        val expectedWavName = receipt.getString("wavFile")
        val expectedGeneration = receipt.getString("generation")

        val intent = Intent(target, ReaderActivity::class.java)
            .putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as ReaderActivity
        try {
            waitUntil(12_000L, { "waiting for cold-reopened ReaderActivity blocks" }) {
                var ready = false
                onMain(instrumentation) {
                    val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ready = (list?.adapter?.count ?: 0) >= 3 && (list?.childCount ?: 0) >= 3
                }
                ready
            }

            val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
            val controller = controllerField.get(activity) as TtsPlaybackController

            // Seek late directly to Block 1 (without preplaying Block 0).
            onMain(instrumentation) {
                val startMethod = ReaderActivity::class.java.getDeclaredMethod(
                    "startPlaybackAt",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
                startMethod.isAccessible = true
                startMethod.invoke(activity, 1, false)
            }

            val samples = JSONArray()
            val observedHighlights = LinkedHashSet<String>()
            val observedBlocks = LinkedHashSet<Int>()
            val observedSources = LinkedHashSet<String>()
            var maxHeadFrames = 0L
            var prevHeadFrames = 0L
            var monotonicIncreases = 0
            var lastKey = ""

            val deadline = SystemClock.uptimeMillis() + 30_000L
            while (SystemClock.uptimeMillis() < deadline) {
                var snapshot: JSONObject? = null
                var finished = false
                onMain(instrumentation) {
                    val head = controller.consumedFrames
                    val blk = controller.currentBlockIndex
                    val src = controller.activeTimingSource.wireName
                    val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    val first = list?.firstVisiblePosition ?: 0
                    var visibleRange: IntRange? = null
                    var visibleText: String? = null
                    var paraHighlighted = false
                    if (list != null && blk >= first && blk < first + list.childCount) {
                        val tv = list.getChildAt(blk - first) as? HighlightTextView
                        if (tv != null) {
                            paraHighlighted = tv.isParagraphHighlighted()
                            visibleRange = tv.currentWordHighlightRange()
                            val full = tv.text?.toString().orEmpty()
                            if (visibleRange != null && visibleRange.last < full.length) {
                                visibleText = full.substring(visibleRange.first, visibleRange.last + 1)
                            }
                        }
                    }
                    if (head > maxHeadFrames) maxHeadFrames = head
                    if (head > prevHeadFrames) {
                        monotonicIncreases++
                        prevHeadFrames = head
                    }
                    if (blk >= 0) observedBlocks.add(blk)
                    if (head > 0L) observedSources.add(src)
                    if (visibleText != null) observedHighlights.add("$blk:$visibleText")

                    val key = "$blk|${visibleRange?.first ?: -1}..${visibleRange?.last ?: -1}|$src|$paraHighlighted"
                    if (key != lastKey && (head > 0L || visibleText != null)) {
                        lastKey = key
                        snapshot = JSONObject().apply {
                            put("uptimeMs", SystemClock.uptimeMillis())
                            put("audioTrackHeadFrames", head)
                            put("blockIndex", blk)
                            put("timingSource", src)
                            put("cacheFile", controller.activeOfflineCacheName)
                            put("generation", controller.activeOfflineGeneration)
                            put("sampleRate", controller.activeOfflineSampleRate)
                            put("paragraphHighlighted", paraHighlighted)
                            put("wordStart", visibleRange?.first ?: -1)
                            put("wordEnd", visibleRange?.let { it.last + 1 } ?: -1)
                            put("visibleHighlightedText", visibleText ?: JSONObject.NULL)
                        }
                    }
                    if (!controller.isPlaying && maxHeadFrames > 0L && observedBlocks.contains(2)) {
                        finished = true
                    }
                }
                snapshot?.let { samples.put(it) }
                if (finished) break
                SystemClock.sleep(25L)
            }

            onMain(instrumentation) { controller.stop() }

            val trace = JSONObject().apply {
                put("tag", tag)
                put("bookId", bookId)
                put("expectedWavFile", expectedWavName)
                put("actualCacheFile", controller.activeOfflineCacheName)
                put("expectedGeneration", expectedGeneration)
                put("actualGeneration", controller.activeOfflineGeneration)
                put("expectedSampleRate", expectSampleRate)
                put("actualSampleRate", controller.activeOfflineSampleRate)
                put("maxAudioTrackHeadFrames", maxHeadFrames)
                put("monotonicHeadIncreases", monotonicIncreases)
                put("observedBlocks", JSONArray(observedBlocks.toList()))
                put("observedTimingSources", JSONArray(observedSources.toList()))
                put("observedVisibleHighlights", JSONArray(observedHighlights.toList()))
                put("transitions", samples)
            }
            val traceFile = File(target.filesDir, "c14_reopen_trace_$tag.json")
            traceFile.writeText(trace.toString(2), Charsets.UTF_8)

            check(controller.activeOfflineCacheName == expectedWavName) {
                "Cache lookup mismatch: expected=$expectedWavName actual=${controller.activeOfflineCacheName}"
            }
            check(controller.activeOfflineGeneration == expectedGeneration) {
                "Generation mismatch: expected=$expectedGeneration actual=${controller.activeOfflineGeneration}"
            }
            check(controller.activeOfflineSampleRate == expectSampleRate) {
                "Sample rate mismatch: expected=$expectSampleRate actual=${controller.activeOfflineSampleRate}"
            }
            check(maxHeadFrames > 0L && monotonicIncreases >= 5) {
                "Expected positive monotonic AudioTrack head progression, got max=$maxHeadFrames inc=$monotonicIncreases"
            }
            check(!observedBlocks.contains(0)) {
                "Late seek to Block 1 must not preplay Block 0; observedBlocks=$observedBlocks"
            }
            check(observedBlocks.contains(1) && observedBlocks.contains(2)) {
                "Expected playback across Block 1 and Block 2; observedBlocks=$observedBlocks"
            }
            check(observedSources.contains(TimingSource.VALIDATED_SENTENCE.wireName)) {
                "Expected TimingSource.VALIDATED_SENTENCE, got $observedSources"
            }
            check(observedHighlights.contains("1:$BLOCK1_S1")) {
                "Missing visible highlight for Block 1 Sentence 1; observed=$observedHighlights"
            }
            check(observedHighlights.contains("1:$BLOCK1_S2")) {
                "Missing visible highlight for Block 1 Sentence 2; observed=$observedHighlights"
            }
            check(observedHighlights.contains("2:$BLOCK2_S1") || observedHighlights.contains("2:$BLOCK2_S2")) {
                "Missing visible highlight for Block 2; observed=$observedHighlights"
            }
            Log.i(TAG, "OFFLINE_REOPEN_OK tag=$tag maxHead=$maxHeadFrames inc=$monotonicIncreases highlights=${observedHighlights.size}")
        } finally {
            onMain(instrumentation) { activity.finish() }
        }
    }

    fun runPreviousDownloadPhase(
        instrumentation: Instrumentation,
        tag: String,
        serverReachable: Boolean,
    ) {
        val target = instrumentation.targetContext
        val receiptFile = File(target.filesDir, "c14_save_receipt_$tag.json")
        check(receiptFile.isFile) { "Missing save receipt ${receiptFile.name}" }
        val receipt = JSONObject(receiptFile.readText(Charsets.UTF_8))
        val bookId = receipt.getString("bookId")
        val expectedWavName = receipt.getString("wavFile")
        val expectedGeneration = receipt.getString("generation")

        val wavFile = File(TtsPlaybackController.offlineDir(target), expectedWavName)
        val blockIds = listOf(0, 1, 2)
        val savedWav = checkNotNull(OfflineAudioCache.validate(wavFile, blockIds)) { "Invalid saved WAV ${wavFile.name}" }
        check(savedWav.sampleRate == receipt.getInt("sampleRate"))
        check(sha256File(wavFile) == receipt.getString("wavSha256")) { "Staged WAV differs from save receipt" }
        val markerFile = OfflineAudioCache.readyFileFor(wavFile)
        check(markerFile.isFile) { "Missing saved WAV ready marker ${markerFile.name}" }
        val originalMarkerText = markerFile.readText(Charsets.UTF_8)

        val savedReaderPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "holos_reader_prefs")
        val savedServerPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(target, "reader_server")

        var activity: ReaderActivity? = null
        var currentFixture: File? = null
        val unavailableWav = File(wavFile.parentFile, "$expectedWavName.r500-unavailable")
        check(!unavailableWav.exists())
        try {
            val prefs = ReaderPreferences(target)
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.speechSpeed = FIXTURE_SPEED
            prefs.autoAdvanceChapter = false

            val markerMap = HashMap<String, String>()
            for (line in originalMarkerText.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) markerMap[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val recordedVoice = markerMap["offlineVoice"]?.takeIf { it.isNotBlank() } ?: "holos-uk"
            val recordedRecipe = markerMap["offlineRecipe"]?.takeIf { it.isNotBlank() }
            val recordedRate = markerMap["offlineSampleRate"]?.toIntOrNull()?.takeIf { it in 8_000..96_000 } ?: 24_000
            val distinctRecipe = if (recordedRecipe == "retest-distinct-recipe-v2") {
                "retest-distinct-recipe-v3"
            } else {
                "retest-distinct-recipe-v2"
            }

            val settings = ReaderServerSettings(target)
            val endpoint = checkNotNull(settings.configured()) { "Missing configured ReaderServerSettings endpoint" }
            check(endpoint.origin.address == receipt.getString("origin")) { "Expected the saved WAV's Server origin" }
            val liveVoice = if (serverReachable) {
                ReaderApiV1(endpoint.origin, endpoint.token, target).discover().live
            } else {
                val origin = endpoint.origin.uri
                val port = if (origin.port == -1) 443 else origin.port
                val connectionError = runCatching {
                    Socket().use { it.connect(InetSocketAddress(origin.host, port), 1_500) }
                }.exceptionOrNull()
                check(connectionError is IOException) { "Stop the saved HTTPS endpoint before the offline phase" }
                null
            }
            val distinctVoice = ReaderVoice(
                voice = recordedVoice,
                recipe = distinctRecipe,
                backend = "ort-cpu",
                sampleRate = recordedRate,
                acceptsPreparedText = true,
            )
            val controlledCaps = ReaderCapabilities(
                maxTextCodePoints = 24_000,
                live = liveVoice ?: distinctVoice,
                offline = ReaderOfflineVoice(
                    voice = distinctVoice,
                    cacheVersion = 1,
                    pauseMs = 250,
                    maxRequestBytes = 512 * 1024,
                    maxChapters = 10,
                    maxBlocksPerChapter = 200,
                    maxSegmentsPerBlock = 32,
                ),
            )
            check(settings.saveTested(endpoint, controlledCaps, endpoint)) { "saveTested failed for retest recipe" }
            check(settings.enableNarration(endpoint)) { "enableNarration failed for retest recipe" }
            check(settings.chooseSingleVoice(endpoint)) { "chooseSingleVoice failed for retest recipe" }
            settings.setFlashSr(endpoint, null)
            check(settings.forNarration()?.origin?.address == endpoint.origin.address)
            val currentProfile = checkNotNull(settings.verifiedSingleVoiceProfile(endpoint))
            check(currentProfile.recipe == distinctRecipe)
            val pronunciationRevision = HolosEngineHolder.getRemotePronunciations(target).revision
            val mode = if (serverReachable) "reachable" else "offline"

            fun installCurrentFixture(): File {
                val generation = sha256Bytes("$expectedGeneration:$distinctRecipe".toByteArray()).take(40)
                val current = File(wavFile.parentFile, expectedWavName.removeSuffix("$expectedGeneration.wav") + "$generation.wav")
                val currentIndex = OfflineAudioCache.indexFileFor(current)
                val currentMarker = OfflineAudioCache.readyFileFor(current)
                check(!current.exists() && !currentIndex.exists() && !currentMarker.exists())
                currentFixture = current
                wavFile.copyTo(current)
                // Distinct valid PCM under the current profile; retain the real WAV's durations and block index.
                RandomAccessFile(current, "rw").use { pcm ->
                    pcm.seek(44L)
                    val firstPcmByte = pcm.readUnsignedByte()
                    pcm.seek(44L)
                    pcm.writeByte(firstPcmByte xor 1)
                }
                OfflineAudioCache.indexFileFor(wavFile).copyTo(currentIndex)
                currentMarker.writeText(
                    markerWithoutProfile(originalMarkerText) +
                        "\nofflineVoice=$recordedVoice\nofflineRecipe=$distinctRecipe\nofflineSampleRate=$recordedRate\n",
                    Charsets.UTF_8,
                )
                checkNotNull(OfflineAudioCache.validate(current, blockIds))
                return current
            }

            fun collectLabels(view: View): String {
                if (view is TextView) return view.text?.toString().orEmpty()
                if (view is ViewGroup) {
                    return (0 until view.childCount)
                        .map { collectLabels(view.getChildAt(it)) }
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                }
                return ""
            }

            fun openAndVerifyPreviousDownload(expectLegacy: Boolean, currentWav: File? = null) {
                val intent = Intent(target, ReaderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val started = instrumentation.startActivitySync(intent) as ReaderActivity
                activity = started
                waitUntil(12_000L, { "waiting for ReaderActivity blocks" }) {
                    var ready = false
                    onMain(instrumentation) {
                        val list = started.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                        ready = (list?.adapter?.count ?: 0) >= 3 && (list?.childCount ?: 0) >= 2
                    }
                    ready
                }

                val cache = ReaderChapterCache(
                    wavFile.parentFile, bookId, receipt.getInt("chapterIndex"), endpoint.origin,
                    FIXTURE_SPEED, started.currentBlocksForTest(),
                    pronunciationRevision = pronunciationRevision, singleVoiceProfile = currentProfile,
                )
                check(cache.find() == currentWav) { "Unexpected current-profile cache before the seek scenario" }
                check(cache.findPreviousOrLegacy()?.wavFile == wavFile) { "Expected the exact previous WAV beside the current profile" }

                val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
                val controller = controllerField.get(started) as TtsPlaybackController
                val playbackError = AtomicReference<String>()
                val firstBlocks = java.util.concurrent.ConcurrentHashMap<Long, Int>()
                val sheetField = ReaderActivity::class.java.getDeclaredField("audioSheet").apply { isAccessible = true }
                val sheet = sheetField.get(started)
                fun <T : View> sheetView(name: String, type: Class<T>): T =
                    type.cast(sheet.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(sheet))!!

                onMain(instrumentation) {
                    val activityListener = checkNotNull(controller.listener)
                    controller.listener = object : TtsPlaybackController.Listener by activityListener {
                        override fun onActiveBlockChanged(blockIndex: Int) {
                            firstBlocks.putIfAbsent(controller.currentSessionGeneration, blockIndex)
                            activityListener.onActiveBlockChanged(blockIndex)
                        }

                        override fun onError(message: String) {
                            activityListener.onError(message)
                            playbackError.set(message)
                        }
                    }
                    ReaderActivity::class.java.getDeclaredMethod("openAudioSheet").apply { isAccessible = true }.invoke(started)
                }

                val route = if (expectLegacy) "legacy" else "previous"
                val cacheCase = if (currentWav == null) "no-current" else "current-available"
                val initialSession = controller.currentSessionGeneration
                val subTv = sheetView("offlineSubTv", TextView::class.java)
                waitUntil(8_000L, { "waiting for AudioSheet previous_narration_download" }) {
                    var clicked = false
                    onMain(instrumentation) {
                        val actionView = subTv.rootView.findViewWithTag<View>("previous_narration_download")
                        if (actionView != null && actionView.visibility == View.VISIBLE && actionView.isEnabled) {
                            val actionLabel = collectLabels(actionView)
                            check(!actionLabel.contains("verified", ignoreCase = true)) {
                                "previous_narration_download mislabeled as verified: $actionLabel"
                            }
                            if (expectLegacy) {
                                check(actionLabel.contains("legacy", ignoreCase = true)) {
                                    "Expected legacy label on previous_narration_download, got: $actionLabel"
                                }
                            } else {
                                check(actionLabel.contains("previous", ignoreCase = true)) {
                                    "Expected previous-download label on previous_narration_download, got: $actionLabel"
                                }
                            }
                            clicked = actionView.performClick()
                        }
                    }
                    clicked
                }

                fun assertPlaying(
                    action: String,
                    before: Long,
                    block: Int? = null,
                    expectedWav: File = wavFile,
                    expectedCacheGeneration: String = expectedGeneration,
                ) {
                    var firstPositiveHead = 0L
                    var advancingHead = 0L
                    var firstBlock: Int? = null
                    waitUntil(10_000L, {
                        "$mode/$route/$cacheCase $action block=$block; actualBlock=${controller.currentBlockIndex} " +
                            "session=${controller.currentSessionGeneration} cache=${controller.activeOfflineCacheName} " +
                            "generation=${controller.activeOfflineGeneration} frames=${controller.consumedFrames}"
                    }) {
                        check(playbackError.get() == null) { "$mode/$route/$action: ${playbackError.get()}" }
                        val generation = controller.currentSessionGeneration
                        val head = controller.consumedFrames
                        firstBlock = firstBlocks[generation]
                        if (generation <= before || head <= 0 || firstBlock == null) return@waitUntil false
                        check(controller.activeOfflineCacheName == expectedWav.name &&
                            controller.activeOfflineGeneration == expectedCacheGeneration &&
                            controller.activeOfflineSampleRate == savedWav.sampleRate
                        ) { "$mode/$route/$action selected ${controller.activeOfflineCacheName} instead of ${expectedWav.name}" }
                        check(block == null || firstBlock == block) {
                            "$mode/$route/$action first audible block was $firstBlock, expected $block"
                        }
                        if (firstPositiveHead == 0L) firstPositiveHead = head
                        advancingHead = head
                        controller.isPlaying && !controller.isPaused && head > firstPositiveHead
                    }
                    Log.i(TAG, "PREVIOUS_SEEK_OK mode=$mode route=$route cacheCase=$cacheCase action=$action " +
                        "block=$firstBlock wav=${expectedWav.name} generation=$expectedCacheGeneration " +
                        "head=$firstPositiveHead->$advancingHead")
                }

                fun scrubTo(block: Int) {
                    val scrubber = sheetView("scrubber", SeekBar::class.java)
                    onMain(instrumentation) {
                        check(scrubber.isShown && scrubber.width > 0 && scrubber.max == blockIds.last())
                        val usableWidth = scrubber.width - scrubber.paddingLeft - scrubber.paddingRight
                        val x = scrubber.paddingLeft + usableWidth * block.toFloat() / scrubber.max
                        val down = SystemClock.uptimeMillis()
                        for ((action, position) in listOf(
                            MotionEvent.ACTION_DOWN to scrubber.width / 2f,
                            MotionEvent.ACTION_MOVE to x,
                            MotionEvent.ACTION_UP to x,
                        )) {
                            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, position, scrubber.height / 2f, 0)
                            try {
                                check(scrubber.dispatchTouchEvent(event)) { "Scrubber rejected touch action $action" }
                            } finally {
                                event.recycle()
                            }
                        }
                    }
                }

                assertPlaying("explicit-play", initialSession)
                var before = controller.currentSessionGeneration
                val scrubTarget = if (controller.currentBlockIndex == blockIds.last()) 1 else blockIds.last()
                scrubTo(scrubTarget)
                assertPlaying("audio-sheet-scrub", before, scrubTarget)

                val mediaToken = checkNotNull(ReaderAudioService.activeSessionToken) { "Missing notification MediaSession" }
                val media = MediaController(target, mediaToken)
                waitUntil(3_000L, { "waiting for MediaSession ACTION_SEEK_TO" }) {
                    ((media.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L
                }
                before = controller.currentSessionGeneration
                media.transportControls.seekTo(0)
                assertPlaying("notification-seek", before, 0)

                before = controller.currentSessionGeneration
                val nextParagraph = sheetView("lyricNext1", TextView::class.java)
                onMain(instrumentation) {
                    check(nextParagraph.text.toString() == BLOCK1_TEXT && nextParagraph.performClick()) {
                        "Audio sheet did not expose the next paragraph from block 0"
                    }
                }
                assertPlaying("next-paragraph", before, 1)

                if (currentWav != null) {
                    // Remove only the selected WAV. A valid, selectable current profile remains available.
                    check(wavFile.renameTo(unavailableWav)) { "Could not make selected WAV unavailable" }
                    check(cache.find() == currentWav && OfflineAudioCache.validate(wavFile, blockIds) == null)
                    before = controller.currentSessionGeneration
                    scrubTo(blockIds.last())
                    waitUntil(8_000L, { "waiting for explicit local playback error" }) {
                        playbackError.get() != null
                    }
                    check(playbackError.get() == "Saved audio is unavailable or corrupted. Please download the chapter again.") {
                        "Expected local WAV failure, not another source: ${playbackError.get()}"
                    }
                    check(!controller.isPlaying && controller.currentSessionGeneration > before && controller.consumedFrames == 0L) {
                        "Invalid selected WAV unexpectedly played audio"
                    }
                    Log.i(TAG, "PREVIOUS_SEEK_OK mode=$mode route=$route cacheCase=$cacheCase action=unavailable-local-no-fallback")

                    // Make the old WAV valid again so normal Play must actively choose the current source.
                    check(unavailableWav.renameTo(wavFile)) { "Could not restore selected WAV before normal Play" }
                    check(cache.findPreviousOrLegacy()?.wavFile == wavFile)
                    playbackError.set(null)
                    before = controller.currentSessionGeneration
                    onMain(instrumentation) { check(sheetView("playCircleBtn", View::class.java).performClick()) }
                    assertPlaying(
                        "normal-play-after-error",
                        before,
                        expectedWav = currentWav,
                        expectedCacheGeneration = checkNotNull(OfflineTimingSidecar.extractRemoteGenerationFromFilename(currentWav)),
                    )
                }
                onMain(instrumentation) {
                    controller.stop()
                    started.finish()
                }
                activity = null
            }

            Log.i(TAG, "PREVIOUS_SEEK_BEGIN mode=$mode tag=$tag")
            openAndVerifyPreviousDownload(expectLegacy = false)
            val currentWav = if (serverReachable) installCurrentFixture() else null
            markerFile.writeText(markerWithoutProfile(originalMarkerText), Charsets.UTF_8)
            openAndVerifyPreviousDownload(expectLegacy = true, currentWav = currentWav)
        } finally {
            activity?.let { a -> runCatching { onMain(instrumentation) { a.finish() } } }
            try {
                if (unavailableWav.exists()) check(unavailableWav.renameTo(wavFile)) { "Could not restore saved WAV" }
                markerFile.writeText(originalMarkerText, Charsets.UTF_8)
                currentFixture?.let { current ->
                    OfflineAudioCache.readyFileFor(current).delete()
                    OfflineAudioCache.indexFileFor(current).delete()
                    current.delete()
                }
            } finally {
                savedServerPrefs.restore()
                savedReaderPrefs.restore()
            }
        }
        Log.i(TAG, "PREVIOUS_SEEK_COMPLETE mode=${if (serverReachable) "reachable" else "offline"} tag=$tag")
    }

    private fun markerWithoutProfile(text: String): String = text.lineSequence()
        .filterNot {
            when (it.substringBefore('=').trim()) {
                "offlineVoice", "offlineRecipe", "offlineSampleRate" -> true
                else -> false
            }
        }
        .joinToString("\n")

    fun runFallbackAndCancellationPhase(
        instrumentation: Instrumentation,
        tag: String,
    ) {
        val target = instrumentation.targetContext
        val receiptFile = File(target.filesDir, "c14_save_receipt_$tag.json")
        check(receiptFile.isFile) { "Missing save receipt ${receiptFile.name}" }
        val receipt = JSONObject(receiptFile.readText(Charsets.UTF_8))
        val wavName = receipt.getString("wavFile")
        val generation = receipt.getString("generation")
        val origin = ReaderOrigin.parse(receipt.getString("origin"))
        val bookId = receipt.getString("bookId")
        val offlineDir = TtsPlaybackController.offlineDir(target)
        val realWav = File(offlineDir, wavName)
        check(realWav.isFile) { "Saved real WAV missing: ${realWav.absolutePath}" }

        val blocks = listOf(
            ReaderBlock(0, BlockType.PARAGRAPH, BLOCK0_TEXT),
            ReaderBlock(1, BlockType.PARAGRAPH, BLOCK1_TEXT),
            ReaderBlock(2, BlockType.PARAGRAPH, BLOCK2_TEXT),
        )
        val workDir = File(target.cacheDir, "c14-fallback-work-${System.nanoTime()}").apply { mkdirs() }
        val results = JSONObject()
        try {
            fun copyBase(sub: String): File {
                val d = File(workDir, sub).apply { mkdirs() }
                val dstWav = File(d, realWav.name)
                realWav.copyTo(dstWav, overwrite = true)
                OfflineAudioCache.indexFileFor(realWav).copyTo(OfflineAudioCache.indexFileFor(dstWav), overwrite = true)
                OfflineAudioCache.readyFileFor(realWav).copyTo(OfflineAudioCache.readyFileFor(dstWav), overwrite = true)
                return dstWav
            }

            // 1. Absent sidecar -> null sidecar, ESTIMATED_FALLBACK on live playback, BLOCK on resolver.
            val absentWav = copyBase("absent")
            val absentValidated = checkNotNull(OfflineAudioCache.validate(absentWav, listOf(0, 1, 2)))
            check(OfflineTimingSidecar.loadForValidatedChapter(absentValidated, blocks, generation) == null)
            val absentResolved = PlaybackTimingResolver.resolveAtBlockElapsed(null, 1, 1000L)
            check(absentResolved.granularity == TimingGranularity.BLOCK && absentResolved.wordStart == null)
            val absentSource = playOneBlockOffline(target, absentWav, blocks, 1)
            check(absentSource == TimingSource.ESTIMATED_FALLBACK) { "Expected ESTIMATED_FALLBACK, got $absentSource" }
            results.put("absentSidecar", JSONObject().apply {
                put("sidecarLoaded", false)
                put("resolverGranularity", absentResolved.granularity.wireName)
                put("playbackTimingSource", absentSource.wireName)
            })

            // 2. Stale / mismatched generation sidecar -> rejected cleanly.
            val staleWav = copyBase("stale")
            val realSidecarJson = JSONObject(OfflineAudioCache.timingSidecarFileFor(realWav).readText(Charsets.UTF_8))
            val staleJson = JSONObject(realSidecarJson.toString()).put("generation", "0".repeat(40))
            OfflineAudioCache.timingSidecarFileFor(staleWav).writeText(staleJson.toString(), Charsets.UTF_8)
            val staleValidated = checkNotNull(OfflineAudioCache.validate(staleWav, listOf(0, 1, 2)))
            check(OfflineTimingSidecar.loadForValidatedChapter(staleValidated, blocks, generation) == null)
            val staleSource = playOneBlockOffline(target, staleWav, blocks, 1)
            check(staleSource == TimingSource.ESTIMATED_FALLBACK) { "Expected ESTIMATED_FALLBACK for stale gen, got $staleSource" }
            results.put("staleGeneration", JSONObject().apply {
                put("sidecarLoaded", false)
                put("playbackTimingSource", staleSource.wireName)
            })

            // 3. Corrupt JSON sidecar -> rejected cleanly.
            val corruptWav = copyBase("corrupt")
            OfflineAudioCache.timingSidecarFileFor(corruptWav).writeText("{corrupt_json", Charsets.UTF_8)
            val corruptValidated = checkNotNull(OfflineAudioCache.validate(corruptWav, listOf(0, 1, 2)))
            check(OfflineTimingSidecar.loadForValidatedChapter(corruptValidated, blocks, generation) == null)
            results.put("corruptJson", JSONObject().put("sidecarLoaded", false))

            // 4. Per-block invalid span (block 1 out-of-bounds utf16End) -> block 1 downgrades to BLOCK_ONLY, block 2 stays VALIDATED_SENTENCE.
            val partialInvalidWav = copyBase("partial_invalid")
            val partialJson = JSONObject(realSidecarJson.toString())
            val blkArr = partialJson.getJSONArray("blocks")
            val blk1Obj = blkArr.getJSONObject(1)
            blk1Obj.getJSONArray("spans").getJSONObject(0).put("utf16End", 99999)
            OfflineAudioCache.timingSidecarFileFor(partialInvalidWav).writeText(partialJson.toString(), Charsets.UTF_8)
            val partialValidated = checkNotNull(OfflineAudioCache.validate(partialInvalidWav, listOf(0, 1, 2)))
            val partialTiming = checkNotNull(OfflineTimingSidecar.loadForValidatedChapter(partialValidated, blocks, generation))
            check(partialTiming.blocksById[1]?.granularity == TimingGranularity.BLOCK)
            check(partialTiming.blocksById[1]?.spans?.isEmpty() == true)
            check(partialTiming.blocksById[2]?.granularity == TimingGranularity.SENTENCE)
            check(TimingSource.forTrack(partialTiming.blocksById[1], hasEstimatedTimeline = true) == TimingSource.BLOCK_ONLY)
            check(TimingSource.forTrack(partialTiming.blocksById[2], hasEstimatedTimeline = true) == TimingSource.VALIDATED_SENTENCE)
            results.put("invalidBlockSpan", JSONObject().apply {
                put("block1Granularity", partialTiming.blocksById[1]?.granularity?.wireName)
                put("block1TimingSource", TimingSource.forTrack(partialTiming.blocksById[1], true).wireName)
                put("block2Granularity", partialTiming.blocksById[2]?.granularity?.wireName)
                put("block2TimingSource", TimingSource.forTrack(partialTiming.blocksById[2], true).wireName)
            })

            // 5. Wrong edition / recipe -> cache miss (does not consume saved WAV or sidecar).
            val wrongEditionCache = ReaderChapterCache(offlineDir, "${bookId}_other_edition", 0, origin, FIXTURE_SPEED, blocks)
            val wrongSpeedCache = ReaderChapterCache(offlineDir, bookId, 0, origin, 1.25f, blocks)
            check(wrongEditionCache.find() == null) { "Wrong edition must not hit saved cache" }
            check(wrongSpeedCache.find() == null) { "Wrong speed/recipe must not hit saved cache" }
            results.put("wrongEditionAndRecipe", JSONObject().apply {
                put("wrongEditionCacheHit", false)
                put("wrongSpeedCacheHit", false)
            })

            // 6. Cancellation while publishing -> throws InterruptedIOException, leaves zero partial files, next open finds null.
            val cancelDir = File(workDir, "cancel_publish").apply { mkdirs() }
            val cancelCache = ReaderChapterCache(cancelDir, "c14_cancel_book", 0, origin, FIXTURE_SPEED, blocks)
            val stageDir = cancelCache.stage()
            val stagedWav = File(stageDir, "chapter.wav")
            realWav.copyTo(stagedWav, overwrite = true)
            OfflineAudioCache.indexFileFor(realWav).copyTo(OfflineAudioCache.indexFileFor(stagedWav), overwrite = true)
            OfflineAudioCache.readyFileFor(realWav).copyTo(OfflineAudioCache.readyFileFor(stagedWav), overwrite = true)
            val stagedRawSidecar = File(stageDir, "chapter.wav.timing.v1.json.raw")
            OfflineAudioCache.timingSidecarFileFor(realWav).copyTo(stagedRawSidecar, overwrite = true)

            val rate = receipt.getInt("sampleRate")
            val fakeVoice = ReaderVoice("holos-uk", "holos-fp32-speaker84-r4", "ort-cpu", rate, acceptsPreparedText = true)
            val fakeOffline = ReaderOfflineVoice(fakeVoice, 2, 260, 2_097_152, 256, 1024, 16)
            val fakeCaps = ReaderCapabilities(2000, fakeVoice, fakeOffline)
            val job = ReaderChapterJob(0, blocks, FIXTURE_SPEED, fakeCaps, fakeOffline, stressify = { it })
            var cancelledDuringPublish = false
            var threwCancel = false
            try {
                cancelCache.publish(
                    stagedWav = stagedWav,
                    job = job,
                    stagedRawTimingSidecar = stagedRawSidecar,
                    onValidated = { cancelledDuringPublish = true },
                    checkActive = { if (cancelledDuringPublish) throw InterruptedIOException("cancelled during publish") },
                )
            } catch (_: InterruptedIOException) {
                threwCancel = true
            } finally {
                stageDir.deleteRecursively()
            }
            check(threwCancel) { "Expected InterruptedIOException on cancellation while publishing" }
            val leftover = cancelDir.listFiles()?.map { it.name }.orEmpty()
            check(leftover.isEmpty()) { "Leftover partial files after publish cancellation: $leftover" }
            check(cancelCache.find() == null) { "Next open consumed partial file after cancellation" }
            results.put("cancelDuringPublish", JSONObject().apply {
                put("threwInterruptedIO", threwCancel)
                put("leftoverFiles", JSONArray(leftover))
                put("nextOpenCacheHit", false)
            })

            val outFile = File(target.filesDir, "c14_fallback_cancel_receipt.json")
            outFile.writeText(results.toString(2), Charsets.UTF_8)
            Log.i(TAG, "FALLBACK_CANCEL_OK")
        } finally {
            runCatching { workDir.deleteRecursively() }
            runCatching { target.deleteSharedPreferences("c14_empty_remote_prefs") }
        }
    }

    private fun playOneBlockOffline(
        context: android.content.Context,
        wavFile: File,
        blocks: List<ReaderBlock>,
        startIdx: Int,
    ): TimingSource {
        val started = CountDownLatch(1)
        val err = AtomicReference<String>()
        // Isolate from remote server prefs so TtsPlaybackController plays the supplied offlineWavFile directly.
        val offlineOnlyContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                if (name == "reader_server") context.getSharedPreferences("c14_empty_remote_prefs", mode)
                else context.getSharedPreferences(name, mode)
        }
        TtsPlaybackController(offlineOnlyContext).use { controller ->
            controller.listener = object : TtsPlaybackController.Listener {
                override fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String) {}
                override fun onActiveBlockChanged(blockIndex: Int) {
                    if (blockIndex == startIdx) started.countDown()
                }
                override fun onChapterFinished(stopForSleepTimer: Boolean) {}
                override fun onError(message: String) {
                    err.set(message)
                    started.countDown()
                }
            }
            check(controller.startFrom(blocks, startIdx, offlineWavFile = wavFile, requireFocusGrant = false) > 0)
            check(started.await(10, TimeUnit.SECONDS)) { "Fallback offline playback did not start" }
            check(err.get() == null) { "Fallback offline playback error: ${err.get()}" }
            SystemClock.sleep(250L)
            val src = controller.activeTimingSource
            controller.stop()
            return src
        }
    }

    private fun writeUkrainianFixtureEpub(file: File, title: String) {
        file.parentFile?.mkdirs()
        val entries = mapOf(
            "META-INF/container.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="EPUB/package.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent(),
            "EPUB/package.opf" to """
                <?xml version="1.0" encoding="utf-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.3">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>$title</dc:title>
                    <dc:creator>Holos C14 QA</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                  </spine>
                </package>
            """.trimIndent(),
            "EPUB/nav.xhtml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                <body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li></ol></nav></body>
                </html>
            """.trimIndent(),
            "EPUB/ch1.xhtml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk">
                <body>
                  <p>$BLOCK0_TEXT</p>
                  <p>$BLOCK1_TEXT</p>
                  <p>$BLOCK2_TEXT</p>
                </body>
                </html>
            """.trimIndent(),
        )
        ZipOutputStream(file.outputStream()).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun onMain(instrumentation: Instrumentation, action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long, diag: () -> String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        error("Timed out after ${timeoutMs}ms: ${diag()}")
    }

    private fun sha256File(file: File): String = sha256Bytes(file.readBytes())

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
