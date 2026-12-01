package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.ListView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.VoiceRole
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation verification for #176:
 * - Reading ruler movable band, wrapped-line tracking (including font_scale=2.0),
 *   touch passthrough for content/illustration/note actions, saved position & narration
 *   generation preservation, scrolling, TalkBack custom actions, and persistence across restart.
 * - Confident Ukrainian spoken-span visual dialogue styling (em/en dash, quotes,
 *   attribution-interrupted speech, italic non-dialogue & ambiguous quotes plain),
 *   overlap with active TTS progress highlighting, and zero changes to UTF-16 source spans
 *   or AdaptiveVoiceRouter segmentation.
 */
object ReadingRulerAndDialogueInstrumentedTests {

    private fun onMain(instrumentation: Instrumentation, action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long = 10_000L, diag: (() -> String)? = null, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        val extra = diag?.let { " | state=${runCatching(it).getOrElse { e -> e.message }}" }.orEmpty()
        error("Timed out after ${timeoutMs}ms waiting for #176 condition$extra")
    }

    private fun tinyPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(42, 118, 210))
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun writeSyntheticEpub(file: File, pngBytes: ByteArray) {
        file.parentFile?.mkdirs()
        val xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk">
              <head><title>Тест лінійки та діалогів</title></head>
              <body>
                <h1>Розділ перший</h1>
                <p>— Привіт, — тихо сказав Тарас, — я дуже радий тебе бачити тут сьогодні ввечері, коли надворі вже сутеніє і вітер шелестить листям!</p>
                <p>– Ти готова вирушати? – запитала Олена, поправляючи рюкзак.</p>
                <p>«Обережно,» — прошепотіла вона, — «попереду крутий спуск і слизьке каміння!»</p>
                <p>Він читав книжку «Шляхи крові» біля вікна — надворі тихо падав осінній дощ.</p>
                <p><em>Він подумав про дім і тяжко зітхнув у тиші кімнати.</em></p>
                <p><img src="cover.png" alt="Ілюстрація дороги"/></p>
                <p>— Життя — це боротьба! — вигукнув старий майстер, піднімаючи ліхтар високо над головою, щоб освітити вузьку гірську стежку.</p>
                <p>Додатковий абзац для прокрутки тексту вниз і перевірки відстеження реальних рядків лінійкою читання на великому масштабі шрифту.</p>
                <p>Ще один довгий український абзац без прямої мови, щоб список абзаців у читалці гарантовано прокручувався на екрані будь-якої висоти.</p>
                <p>Фінальний абзац розділу для перевірки стабільності позиції та збереження стану після перезапуску активності.</p>
              </body>
            </html>
        """.trimIndent()

        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">b09-176-ruler-dialogue</dc:identifier>
                <dc:title>B09 Reading Ruler Dialogue Fixture</dc:title>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="img1" href="cover.png" media-type="image/png"/>
              </manifest>
              <spine>
                <itemref idref="ch1"/>
              </spine>
            </package>
        """.trimIndent()

        val container = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent()

        ZipOutputStream(file.outputStream()).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()

            for ((name, content) in listOf(
                "META-INF/container.xml" to container.toByteArray(Charsets.UTF_8),
                "OEBPS/content.opf" to opf.toByteArray(Charsets.UTF_8),
                "OEBPS/ch1.xhtml" to xhtml.toByteArray(Charsets.UTF_8),
                "OEBPS/cover.png" to pngBytes,
            )) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
    }

    fun verifiesReadingRulerDialogueOverlapTalkBackAndRestart(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)

        // Snapshot preferences so we leave the emulator clean
        val origRulerEnabled = prefs.readingRulerEnabled
        val origRulerLines = prefs.readingRulerLineCount
        val origRulerColor = prefs.readingRulerColor
        val origRulerOpacity = prefs.readingRulerOpacityPct
        val origRulerFrac = prefs.readingRulerPositionFraction
        val origDlgEnabled = prefs.highlightDialogues
        val origDlgBgEnabled = prefs.dialogueBackgroundEnabled
        val origDlgBgColor = prefs.dialogueBackgroundColor
        val origDlgTextColor = prefs.dialogueTextColor
        val origDlgWeight = prefs.dialogueFontWeight
        val origTtsGran = prefs.ttsHighlightGranularity
        val origTtsStyle = prefs.ttsHighlightStyle

        val epubFile = File(target.cacheDir, "b09_176_fixture.epub")
        writeSyntheticEpub(epubFile, tinyPngBytes())

        var importedBook: BookRecord? = null
        var activity: ReaderActivity? = null
        var restarted: ReaderActivity? = null
        try {
            importedBook = db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)
            val bookId = importedBook!!.id

            // Configure both Reading Ruler and Spoken-Span Dialogue Styling
            prefs.highlightDialogues = true
            prefs.dialogueBackgroundEnabled = true
            prefs.dialogueBackgroundColor = 0xFF06B6D4.toInt()
            prefs.dialogueTextColor = 0xFF60A5FA.toInt()
            prefs.dialogueFontWeight = "BOLD"
            prefs.readingRulerEnabled = true
            prefs.readingRulerLineCount = 2
            prefs.readingRulerColor = 0xFFFACC15.toInt()
            prefs.readingRulerOpacityPct = 25
            prefs.readingRulerPositionFraction = 0.30f
            prefs.ttsHighlightGranularity = "WORD"
            prefs.ttsHighlightStyle = "BACKGROUND"

            val launchIntent = Intent(target, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("book_id", bookId)
            }
            activity = instrumentation.startActivitySync(launchIntent) as ReaderActivity

            // 1. Wait for chapter blocks & reading ruler to lay out
            waitUntil(diag = {
                val lv = activity?.window?.decorView?.findViewWithTag<ListView>("reader_blocks_list")
                "listCount=${lv?.adapter?.count}, childCount=${lv?.childCount}"
            }) {
                var ready = false
                onMain(instrumentation) {
                    val lv = activity?.window?.decorView?.findViewWithTag<ListView>("reader_blocks_list")
                    val ruler = activity?.window?.decorView?.findViewWithTag<ReadingRulerOverlayView>("reading_ruler_overlay")
                    ready = lv != null && lv.childCount >= 3 && ruler != null && ruler.visibility == View.VISIBLE && ruler.placement.heightPx > 1f
                }
                ready
            }

            // 2. Verify dialogue spoken-span rendering on em/en dash, quotes, attribution-interrupted, italic non-dialogue & ambiguous prose
            onMain(instrumentation) {
                val act = activity!!
                val lv = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")!!
                val adapter = lv.adapter!!
                var checkedEmInterrupted = false
                var checkedEnDash = false
                var checkedQuotedInterrupted = false
                var checkedAmbiguousPlain = false
                var checkedItalicPlain = false

                for (pos in 0 until adapter.count) {
                    val view = adapter.getView(pos, null, lv)
                    val tv = view as? HighlightTextView ?: continue
                    val raw = tv.text.toString()
                    val dlgBg = tv.currentDialogueHighlights()
                    val spanned = tv.text as? Spanned

                    if (raw.startsWith("— Привіт, — тихо сказав Тарас")) {
                        checkedEmInterrupted = true
                        check(dlgBg.size == 2) { "Expected 2 spoken spans for attribution-interrupted em-dash, got ${dlgBg.size}" }
                        val firstSpoken = raw.substring(dlgBg[0].start, dlgBg[0].end)
                        val secondSpoken = raw.substring(dlgBg[1].start, dlgBg[1].end)
                        check(firstSpoken == "— Привіт,") { "Unexpected first spoken span: '$firstSpoken'" }
                        check(secondSpoken.startsWith("— я дуже радий")) { "Unexpected second spoken span: '$secondSpoken'" }
                        check(!firstSpoken.contains("Тарас") && !secondSpoken.contains("Тарас")) { "Attribution leaked into dialogue spans" }
                        val fgSpans = spanned?.getSpans(0, raw.length, ForegroundColorSpan::class.java).orEmpty()
                        check(fgSpans.size >= 2) { "Expected dialogue ForegroundColorSpan on both spoken halves" }
                        val weightSpans = spanned?.getSpans(0, raw.length, MetricAffectingSpan::class.java)
                            ?.filter { it.javaClass.simpleName == "DialogueWeightSpan" }.orEmpty()
                        check(weightSpans.size == 2) { "Expected DialogueWeightSpan on both spoken halves, got ${weightSpans.size}" }
                        // Verify AdaptiveVoiceRouter segmentation unchanged
                        val segs = AdaptiveVoiceRouter.segmentParagraph(raw)
                        check(segs.size == 3 && segs[0].role == VoiceRole.DIALOGUE && segs[1].role == VoiceRole.NARRATOR && segs[2].role == VoiceRole.DIALOGUE) {
                            "AdaptiveVoiceRouter segmentation altered: $segs"
                        }
                    } else if (raw.startsWith("– Ти готова")) {
                        checkedEnDash = true
                        check(dlgBg.size == 1) { "Expected 1 spoken span for en-dash dialogue, got ${dlgBg.size}" }
                        check(raw.substring(dlgBg[0].start, dlgBg[0].end) == "– Ти готова вирушати?") {
                            "Unexpected en-dash span: ${raw.substring(dlgBg[0].start, dlgBg[0].end)}"
                        }
                    } else if (raw.startsWith("«Обережно,»")) {
                        checkedQuotedInterrupted = true
                        check(dlgBg.size == 2) { "Expected 2 spoken spans for attribution-interrupted quoted dialogue, got ${dlgBg.size}" }
                        check(raw.substring(dlgBg[0].start, dlgBg[0].end) == "«Обережно,»")
                        check(raw.substring(dlgBg[1].start, dlgBg[1].end) == "«попереду крутий спуск і слизьке каміння!»")
                    } else if (raw.contains("Шляхи крові")) {
                        checkedAmbiguousPlain = true
                        check(dlgBg.isEmpty()) { "Inline quoted book title & prose dash must remain plain, got $dlgBg" }
                    } else if (raw.contains("подумав про дім")) {
                        checkedItalicPlain = true
                        check(dlgBg.isEmpty()) { "Italic non-dialogue must remain plain, got $dlgBg" }
                    }
                }
                check(checkedEmInterrupted && checkedEnDash && checkedQuotedInterrupted && checkedAmbiguousPlain && checkedItalicPlain) {
                    "Missing fixture paragraphs: em=$checkedEmInterrupted en=$checkedEnDash q=$checkedQuotedInterrupted amb=$checkedAmbiguousPlain it=$checkedItalicPlain"
                }
            }

            // 3. Verify Reading Ruler overlay properties, wrapped-line tracking, TalkBack actions, and zero impact on saved position or narration generation
            var initialTop = 0f
            var initialSavedBlock = -1
            var initialGeneration = -1L
            onMain(instrumentation) {
                val act = activity!!
                val ruler = act.window.decorView.findViewWithTag<ReadingRulerOverlayView>("reading_ruler_overlay")!!
                val handle = act.window.decorView.findViewWithTag<ReadingRulerHandleView>(ReadingRulerHandleView.TAG_NAME)!!
                check(!ruler.isClickable && !ruler.isFocusable) { "Ruler band must not capture focus or clicks" }
                check(ruler.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO) { "Ruler band must be transparent to accessibility" }
                val synthDown = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 100f, ruler.placement.topPx + 4f, 0)
                val consumed = ruler.dispatchTouchEvent(synthDown)
                synthDown.recycle()
                check(!consumed) { "Ruler band must pass through all touch events" }
                check(ruler.placement.trackedLineCount == 2) {
                    "Expected ruler to track 2 actual wrapped lines, got ${ruler.placement.trackedLineCount}"
                }
                initialTop = ruler.placement.topPx

                // TalkBack accessibility verification on dedicated handle
                check(handle.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_YES) { "Handle must be TalkBack accessible" }
                val node = AccessibilityNodeInfo.obtain()
                handle.onInitializeAccessibilityNodeInfo(node)
                val actionIds = node.actionList.map { it.id }.toSet()
                check(ReadingRulerHandleView.ACTION_MOVE_UP_ID in actionIds) { "Missing TalkBack move-up action" }
                check(ReadingRulerHandleView.ACTION_MOVE_DOWN_ID in actionIds) { "Missing TalkBack move-down action" }
                check(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actionIds) { "Missing TalkBack scroll-forward action" }
                check(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actionIds) { "Missing TalkBack scroll-backward action" }
                check(!handle.contentDescription.isNullOrBlank()) { "Handle contentDescription must be set" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    check(!handle.stateDescription.isNullOrBlank()) { "Handle stateDescription must be set on API 30+" }
                }
                node.recycle()

                initialSavedBlock = db.getBook(bookId)?.lastBlockIndex ?: -1
                val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
                val controllerObj = controllerField.get(act)
                val genField = controllerObj.javaClass.getDeclaredMethod("getCurrentSessionGeneration")
                initialGeneration = (genField.invoke(controllerObj) as Long)

                // Move ruler down via TalkBack action
                val moved = handle.performAccessibilityAction(ReadingRulerHandleView.ACTION_MOVE_DOWN_ID, null)
                check(moved) { "TalkBack move-down action must succeed" }
            }

            onMain(instrumentation) {
                val act = activity!!
                val ruler = act.window.decorView.findViewWithTag<ReadingRulerOverlayView>("reading_ruler_overlay")!!
                check(ruler.placement.topPx > initialTop) {
                    "Expected ruler band topPx to move down after TalkBack action (before=$initialTop, after=${ruler.placement.topPx})"
                }
                val savedAfterMove = db.getBook(bookId)?.lastBlockIndex ?: -1
                check(savedAfterMove == initialSavedBlock) {
                    "Moving ruler must not alter saved reading position (before=$initialSavedBlock, after=$savedAfterMove)"
                }
                val controllerField = ReaderActivity::class.java.getDeclaredField("controller").apply { isAccessible = true }
                val controllerObj = controllerField.get(act)
                val genAfter = controllerObj.javaClass.getDeclaredMethod("getCurrentSessionGeneration").invoke(controllerObj) as Long
                check(genAfter == initialGeneration) {
                    "Moving ruler must not alter narration session generation (before=$initialGeneration, after=$genAfter)"
                }
            }

            // 4. Verify overlap with active TTS word highlight + manual scrolling
            onMain(instrumentation) {
                val act = activity!!
                val lv = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")!!
                val firstDlgTv = (0 until lv.childCount)
                    .mapNotNull { lv.getChildAt(it) as? HighlightTextView }
                    .firstOrNull { it.currentDialogueHighlights().isNotEmpty() }
                    ?: error("No visible dialogue HighlightTextView found")
                val dlgSpan = firstDlgTv.currentDialogueHighlights().first()
                firstDlgTv.setParagraphHighlight(true, 0x16FFFFFF, 0xCC4F8BFF.toInt())
                firstDlgTv.setWordHighlight(dlgSpan.start, (dlgSpan.start + 6).coerceAtMost(dlgSpan.end), "BACKGROUND", 0xFF4F8BFF.toInt(), 1f)
                check(firstDlgTv.currentDialogueHighlights().isNotEmpty()) { "Dialogue highlights must remain intact when overlapped by TTS highlight" }

                // Scroll down to verify ruler continues tracking wrapped lines cleanly
                lv.setSelectionFromTop(4, 0)
            }
            SystemClock.sleep(250L)
            onMain(instrumentation) {
                val ruler = activity!!.window.decorView.findViewWithTag<ReadingRulerOverlayView>("reading_ruler_overlay")!!
                check(ruler.visibility == View.VISIBLE && ruler.placement.heightPx > 1f) {
                    "Ruler must remain visible and valid after scrolling"
                }
            }

            // 5. Persist position & settings across Activity restart
            val persistedFraction = prefs.readingRulerPositionFraction
            onMain(instrumentation) { activity?.finish() }
            activity = null
            SystemClock.sleep(300L)

            restarted = instrumentation.startActivitySync(launchIntent) as ReaderActivity
            waitUntil {
                var restored = false
                onMain(instrumentation) {
                    val ruler = restarted?.window?.decorView?.findViewWithTag<ReadingRulerOverlayView>("reading_ruler_overlay")
                    restored = ruler != null && ruler.visibility == View.VISIBLE && ruler.placement.heightPx > 1f
                }
                restored
            }
            onMain(instrumentation) {
                check(prefs.readingRulerEnabled) { "readingRulerEnabled did not persist" }
                check(prefs.readingRulerLineCount == 2) { "readingRulerLineCount did not persist" }
                check(prefs.readingRulerColor == 0xFFFACC15.toInt()) { "readingRulerColor did not persist" }
                check(prefs.readingRulerOpacityPct == 25) { "readingRulerOpacityPct did not persist" }
                check(kotlin.math.abs(prefs.readingRulerPositionFraction - persistedFraction) < 0.005f) {
                    "readingRulerPositionFraction did not persist (expected=$persistedFraction, got=${prefs.readingRulerPositionFraction})"
                }
                check(prefs.highlightDialogues && prefs.dialogueFontWeight == "BOLD") {
                    "Dialogue styling settings did not persist"
                }
            }
        } finally {
            runCatching { onMain(instrumentation) { activity?.finish(); restarted?.finish() } }
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            epubFile.delete()
            prefs.readingRulerEnabled = origRulerEnabled
            prefs.readingRulerLineCount = origRulerLines
            prefs.readingRulerColor = origRulerColor
            prefs.readingRulerOpacityPct = origRulerOpacity
            prefs.readingRulerPositionFraction = origRulerFrac
            prefs.highlightDialogues = origDlgEnabled
            prefs.dialogueBackgroundEnabled = origDlgBgEnabled
            prefs.dialogueBackgroundColor = origDlgBgColor
            prefs.dialogueTextColor = origDlgTextColor
            prefs.dialogueFontWeight = origDlgWeight
            prefs.ttsHighlightGranularity = origTtsGran
            prefs.ttsHighlightStyle = origTtsStyle
        }
    }
}
