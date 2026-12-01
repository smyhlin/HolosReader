package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.tts.ReaderPreferences
import com.reader.chapterpull.view.ChapterPullLayout
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation tests for #173 reading controls:
 * - Default-off migration safety for chapter swipe & fullscreen status overlay
 * - Accessible >=48dp Switch toggles in ReaderSettingsActivity + 200% font-scale layout safety
 * - Persistence across `am force-stop` (split into stage + verify phases)
 * - Horizontal chapter swipe continuity (next/previous), first/last chapter boundary guards,
 *   system edge-back inset exclusion, coexistence with vertical scroll, canceled gesture safety,
 *   disabled-mode safety, and non-overlapping compact fullscreen clock/battery status overlay.
 */
object ReaderChapterSwipeInstrumentedTests {

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(i)))
            }
        }
    }

    private fun onMain(instrumentation: Instrumentation, action: () -> Unit) {
        var failure: Throwable? = null
        instrumentation.runOnMainSync { failure = runCatching(action).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun waitUntil(timeoutMs: Long = 8_000L, diag: (() -> String)? = null, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        val extra = diag?.let { " | state=${runCatching(it).getOrElse { e -> e.message }}" }.orEmpty()
        error("Timed out after ${timeoutMs}ms waiting for Reader UI condition$extra")
    }

    private fun writeSyntheticEpub(file: File, entries: Map<String, String>) {
        file.parentFile?.mkdirs()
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

    private fun visibleFirstBlockText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return ""
        val firstPos = list.firstVisiblePosition
        if (firstPos < 0 || firstPos >= (list.adapter?.count ?: 0)) return ""
        val child = list.getChildAt(0) ?: return ""
        return descendants(child).filterIsInstance<TextView>().map { it.text.toString() }.joinToString(" ")
    }

    private fun visibleFirstPosition(activity: ReaderActivity): Int {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return -1
        return list.firstVisiblePosition
    }

    private fun dispatchDrag(
        instrumentation: Instrumentation,
        target: View,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        steps: Int = 10,
        stepDurationMs: Long = 14L,
        cancelAtEnd: Boolean = false,
    ) {
        val downTime = SystemClock.uptimeMillis()
        onMain(instrumentation) {
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY, 0)
            target.dispatchTouchEvent(down)
            down.recycle()
        }
        for (i in 1..steps) {
            val frac = i.toFloat() / steps.toFloat()
            val x = startX + (endX - startX) * frac
            val y = startY + (endY - startY) * frac
            val t = downTime + i * stepDurationMs
            SystemClock.sleep(stepDurationMs)
            onMain(instrumentation) {
                val move = MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0)
                target.dispatchTouchEvent(move)
                move.recycle()
            }
        }
        val endTime = downTime + (steps + 1) * stepDurationMs
        onMain(instrumentation) {
            val action = if (cancelAtEnd) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
            val end = MotionEvent.obtain(downTime, endTime, action, endX, endY, 0)
            target.dispatchTouchEvent(end)
            end.recycle()
        }
    }

    private fun assertAccessibleSwitchToggle(view: View, density: Float, expectedChecked: Boolean, screenWidth: Int) {
        val min48Px = (48f * density).toInt()
        check(view.visibility == View.VISIBLE) { "Toggle ${view.tag} should be VISIBLE" }
        check(view.height >= min48Px) {
            "Toggle ${view.tag} height=${view.height}px < 48dp (${min48Px}px)"
        }
        check(view.isFocusable) { "Toggle ${view.tag} must be focusable for TalkBack" }
        check(!view.contentDescription.isNullOrBlank()) { "Toggle ${view.tag} must have non-blank contentDescription" }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        check(loc[0] >= 0 && loc[0] + view.width <= screenWidth + 2) {
            "Toggle ${view.tag} clipped horizontally: left=${loc[0]}, right=${loc[0] + view.width}, screenWidth=$screenWidth"
        }
        val node = AccessibilityNodeInfo.obtain()
        try {
            view.onInitializeAccessibilityNodeInfo(node)
            check(node.className?.toString() == android.widget.Switch::class.java.name) {
                "Toggle ${view.tag} accessibility className=${node.className}"
            }
            check(node.isCheckable) { "Toggle ${view.tag} must report isCheckable=true" }
            check(node.isChecked == expectedChecked) {
                "Toggle ${view.tag} expected isChecked=$expectedChecked, got ${node.isChecked}"
            }
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    /**
     * Phase 1 (before `am force-stop`): verifies default-off migration when keys are absent,
     * verifies >=48dp / TalkBack / 200%-font-scale layout of the new Behavior settings toggles,
     * enables both toggles via real UI clicks, and flushes SharedPreferences to disk.
     */
    fun stageDefaultOffMigrationAndEnableControls(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val rawPrefs = target.applicationContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
        check(
            rawPrefs.edit()
                .remove("chapter_swipe_enabled")
                .remove("fullscreen_status_overlay_enabled")
                .putString("app_language", AppStrings.LANG_EN)
                .commit(),
        ) { "Failed to clear migration keys in SharedPreferences" }

        val prefs = ReaderPreferences(target)
        check(!prefs.chapterSwipeEnabled) { "chapterSwipeEnabled must default to false for migration safety" }
        check(!prefs.fullscreenStatusOverlayEnabled) { "fullscreenStatusOverlayEnabled must default to false for migration safety" }

        var settingsActivity: ReaderSettingsActivity? = null
        try {
            val intent = Intent(target, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 3)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            settingsActivity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val activity = checkNotNull(settingsActivity)

            waitUntil {
                var ready = false
                onMain(instrumentation) {
                    val swipeRow = activity.window.decorView.findViewWithTag<View>("settings_toggle_chapter_swipe")
                    val statusRow = activity.window.decorView.findViewWithTag<View>("settings_toggle_fullscreen_status")
                    ready = swipeRow != null && statusRow != null && swipeRow.height > 0 && statusRow.height > 0
                }
                ready
            }

            onMain(instrumentation) {
                val density = activity.resources.displayMetrics.density
                val screenWidth = activity.resources.displayMetrics.widthPixels
                val swipeRow = checkNotNull(activity.window.decorView.findViewWithTag<View>("settings_toggle_chapter_swipe"))
                val statusRow = checkNotNull(activity.window.decorView.findViewWithTag<View>("settings_toggle_fullscreen_status"))

                assertAccessibleSwitchToggle(swipeRow, density, expectedChecked = false, screenWidth = screenWidth)
                assertAccessibleSwitchToggle(statusRow, density, expectedChecked = false, screenWidth = screenWidth)

                // Verify no vertical overlap between adjacent rows (critical at 200% font scale)
                val swipeLoc = IntArray(2)
                val statusLoc = IntArray(2)
                swipeRow.getLocationOnScreen(swipeLoc)
                statusRow.getLocationOnScreen(statusLoc)
                check(swipeLoc[1] + swipeRow.height <= statusLoc[1] + 2) {
                    "Settings rows overlap at font_scale=${activity.resources.configuration.fontScale}: " +
                        "swipeBottom=${swipeLoc[1] + swipeRow.height}, statusTop=${statusLoc[1]}"
                }

                // Toggle both ON via real clicks
                swipeRow.performClick()
                statusRow.performClick()

                assertAccessibleSwitchToggle(swipeRow, density, expectedChecked = true, screenWidth = screenWidth)
                assertAccessibleSwitchToggle(statusRow, density, expectedChecked = true, screenWidth = screenWidth)
            }

            // Ensure disk write completes before an immediate external `am force-stop`.
            check(
                rawPrefs.edit()
                    .putBoolean("chapter_swipe_enabled", prefs.chapterSwipeEnabled)
                    .putBoolean("fullscreen_status_overlay_enabled", prefs.fullscreenStatusOverlayEnabled)
                    .commit(),
            ) { "Failed to commit enabled flags" }
            check(prefs.chapterSwipeEnabled) { "chapterSwipeEnabled should be true after toggle click" }
            check(prefs.fullscreenStatusOverlayEnabled) { "fullscreenStatusOverlayEnabled should be true after toggle click" }
        } finally {
            settingsActivity?.let { act -> onMain(instrumentation) { act.finish() } }
        }
    }

    /**
     * Phase 2 (after `am force-stop`): verifies persisted flags survived process termination,
     * exercises horizontal chapter swipe, boundary guards, edge-back exclusion, vertical scroll
     * coexistence, canceled gesture safety, disabled-mode guard, and fullscreen status overlay layout.
     */
    fun verifyPersistedControlsAndSwipeCoexistence(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val db = BookDatabase(target)

        check(prefs.chapterSwipeEnabled) { "chapterSwipeEnabled did not persist across am force-stop" }
        check(prefs.fullscreenStatusOverlayEnabled) { "fullscreenStatusOverlayEnabled did not persist across am force-stop" }

        val origFullscreen = prefs.fullscreenMode
        val origShowFooter = prefs.showFooter
        val origFooterHidden = prefs.footerTapHidden
        val origReduceMotion = prefs.reduceMotionEnabled
        val tempEpub = File(target.cacheDir, "a18-chapter-swipe-fixture.epub")
        var importedBook: BookRecord? = null
        var readerActivity: ReaderActivity? = null

        try {
            prefs.fullscreenMode = true
            prefs.showFooter = true
            prefs.footerTapHidden = false
            prefs.reduceMotionEnabled = true

            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:a18-chapter-swipe-fixture</dc:identifier>
                    <dc:title>A18 Chapter Swipe Fixture</dc:title>
                    <dc:creator>Holos Test</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch0" href="text/ch0.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch0"/>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
            """.trimIndent()
            val container = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="EPUB/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent()
            fun chapterHtml(marker: String): String = buildString {
                append("<html><body><h1>$marker</h1>")
                repeat(35) { idx ->
                    append("<p>$marker paragraph number $idx with enough readable text to fill multiple lines and require vertical scrolling in the reader viewport.</p>")
                }
                append("</body></html>")
            }

            writeSyntheticEpub(
                tempEpub,
                mapOf(
                    "META-INF/container.xml" to container,
                    "EPUB/content.opf" to opf,
                    "EPUB/text/ch0.xhtml" to chapterHtml("CHAPTER_ONE_MARKER"),
                    "EPUB/text/ch1.xhtml" to chapterHtml("CHAPTER_TWO_MARKER"),
                    "EPUB/text/ch2.xhtml" to chapterHtml("CHAPTER_THREE_MARKER"),
                ),
            )

            importedBook = db.importFromUri(android.net.Uri.fromFile(tempEpub), tempEpub.name)
            val book = checkNotNull(importedBook)

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            readerActivity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(readerActivity)

            // 1. Wait for Chapter 0 to commit
            waitUntil(diag = { visibleFirstBlockText(reader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("CHAPTER_ONE_MARKER")
                }
                ok
            }

            // 2. Verify compact fullscreen clock/battery status overlay is hidden while chrome is visible,
            // then appears cleanly (non-overlapping, even at 200% font scale) once reader chrome is toggled off.
            onMain(instrumentation) {
                val statusTv = checkNotNull(reader.window.decorView.findViewWithTag<TextView>("reader_fullscreen_status_overlay"))
                check(statusTv.visibility == View.GONE) {
                    "Fullscreen status overlay should stay GONE while reader chrome is visible"
                }
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                val firstChild = checkNotNull(listView.getChildAt(0)) { "No visible block child to toggle chrome" }
                firstChild.performClick()
            }
            waitUntil {
                var visible = false
                onMain(instrumentation) {
                    val statusTv = reader.window.decorView.findViewWithTag<TextView>("reader_fullscreen_status_overlay")
                    visible = statusTv?.visibility == View.VISIBLE && statusTv.width > 0
                }
                visible
            }

            var pullLayoutRef: ChapterPullLayout? = null
            var pullWidth = 0
            var pullHeight = 0
            onMain(instrumentation) {
                val statusTv = checkNotNull(reader.window.decorView.findViewWithTag<TextView>("reader_fullscreen_status_overlay"))
                val footerTv = checkNotNull(reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter"))
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                val pull = checkNotNull(reader.window.decorView.findViewWithTag<ChapterPullLayout>("reader_chapter_pull_layout"))
                pullLayoutRef = pull
                pullWidth = pull.width
                pullHeight = pull.height

                check(statusTv.visibility == View.VISIBLE) { "Fullscreen status overlay should be VISIBLE when opted in and chrome is hidden" }
                check(statusTv.text.toString().isNotBlank()) { "Fullscreen status overlay text must not be blank" }
                check(!statusTv.contentDescription.isNullOrBlank()) { "Fullscreen status overlay must have TalkBack contentDescription" }

                val statusLoc = IntArray(2)
                val footerLoc = IntArray(2)
                val listLoc = IntArray(2)
                statusTv.getLocationOnScreen(statusLoc)
                footerTv.getLocationOnScreen(footerLoc)
                listView.getLocationOnScreen(listLoc)

                // Overlay sits below blocksListView and to the left of footerCounterTv with zero overlap
                check(statusLoc[1] >= listLoc[1] + listView.height - 2) {
                    "Fullscreen status overlay overlaps reading text: statusTop=${statusLoc[1]}, listBottom=${listLoc[1] + listView.height}"
                }
                check(statusLoc[0] + statusTv.width <= footerLoc[0] + 2) {
                    "Fullscreen status overlay overlaps footer counter: statusRight=${statusLoc[0] + statusTv.width}, footerLeft=${footerLoc[0]}"
                }
            }

            val pullLayout = checkNotNull(pullLayoutRef)
            check(pullWidth > 200 && pullHeight > 200) { "Invalid ChapterPullLayout size: ${pullWidth}x${pullHeight}" }
            val midY = pullHeight * 0.50f

            // 3. First-chapter boundary guard: swipe left-to-right (PREVIOUS) on Ch 0 must stay on Ch 0
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.25f, midY, pullWidth * 0.78f, midY)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_ONE_MARKER")) {
                    "First-chapter boundary guard failed; left Ch 0: ${visibleFirstBlockText(reader)}"
                }
            }

            // 4. Edge-back exclusion guard: swipe starting in right edge gutter (width - 10px) must NOT navigate to Ch 1
            dispatchDrag(instrumentation, pullLayout, pullWidth - 10f, midY, pullWidth * 0.30f, midY)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_ONE_MARKER")) {
                    "Right edge-back exclusion guard failed; navigated from edge: ${visibleFirstBlockText(reader)}"
                }
            }

            // 5. Coexistence with vertical scroll: vertical drag with minor horizontal jitter scrolls ListView and stays on Ch 0
            val posBeforeScroll = visibleFirstPosition(reader)
            dispatchDrag(
                instrumentation,
                pullLayout,
                pullWidth * 0.50f,
                pullHeight * 0.76f,
                pullWidth * 0.50f + 16f,
                pullHeight * 0.22f,
            )
            SystemClock.sleep(350L)
            onMain(instrumentation) {
                val posAfterScroll = visibleFirstPosition(reader)
                check(posAfterScroll > posBeforeScroll) {
                    "Vertical scroll did not advance ListView: before=$posBeforeScroll, after=$posAfterScroll"
                }
                check(visibleFirstBlockText(reader).contains("CHAPTER_ONE_MARKER")) {
                    "Vertical scroll unexpectedly triggered chapter swipe: ${visibleFirstBlockText(reader)}"
                }
            }

            // 6. Forward horizontal chapter swipe: Ch 0 -> Ch 1
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.78f, midY, pullWidth * 0.22f, midY)
            waitUntil(diag = { visibleFirstBlockText(reader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("CHAPTER_TWO_MARKER")
                }
                ok
            }

            // 7. Forward horizontal chapter swipe: Ch 1 -> Ch 2
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.78f, midY, pullWidth * 0.22f, midY)
            waitUntil(diag = { visibleFirstBlockText(reader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("CHAPTER_THREE_MARKER")
                }
                ok
            }

            // 8. Last-chapter boundary guard: swipe right-to-left (NEXT) on Ch 2 must stay on Ch 2
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.78f, midY, pullWidth * 0.22f, midY)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_THREE_MARKER")) {
                    "Last-chapter boundary guard failed; left Ch 2: ${visibleFirstBlockText(reader)}"
                }
            }

            // 9. Left edge-back exclusion guard on Ch 2: drag starting at x=10px must NOT navigate back to Ch 1
            dispatchDrag(instrumentation, pullLayout, 10f, midY, pullWidth * 0.75f, midY)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_THREE_MARKER")) {
                    "Left edge-back exclusion guard failed; navigated from edge: ${visibleFirstBlockText(reader)}"
                }
            }

            // 10. Backward horizontal chapter swipe: Ch 2 -> Ch 1
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.22f, midY, pullWidth * 0.78f, midY)
            waitUntil(diag = { visibleFirstBlockText(reader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("CHAPTER_TWO_MARKER")
                }
                ok
            }

            // 11. Canceled gesture must NOT change chapter or saved position
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.78f, midY, pullWidth * 0.22f, midY, cancelAtEnd = true)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_TWO_MARKER")) {
                    "Canceled gesture unexpectedly navigated chapter: ${visibleFirstBlockText(reader)}"
                }
            }

            // 12. Disabled-mode guard: disabling chapterSwipeEnabled prevents horizontal swipe navigation
            prefs.chapterSwipeEnabled = false
            dispatchDrag(instrumentation, pullLayout, pullWidth * 0.78f, midY, pullWidth * 0.22f, midY)
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstBlockText(reader).contains("CHAPTER_TWO_MARKER")) {
                    "Disabled chapter swipe unexpectedly navigated chapter: ${visibleFirstBlockText(reader)}"
                }
            }
        } finally {
            readerActivity?.let { act -> onMain(instrumentation) { act.finish() } }
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            tempEpub.delete()
            prefs.chapterSwipeEnabled = false
            prefs.fullscreenStatusOverlayEnabled = false
            prefs.fullscreenMode = origFullscreen
            prefs.showFooter = origShowFooter
            prefs.footerTapHidden = origFooterHidden
            prefs.reduceMotionEnabled = origReduceMotion
        }
    }
}
