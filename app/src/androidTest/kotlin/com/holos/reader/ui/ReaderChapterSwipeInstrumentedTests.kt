package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.HorizontalScrollView
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.EpubStreamingParser
import java.util.zip.ZipFile
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.TtsPlaybackController
import com.reader.chapterpull.view.ChapterPullLayout
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin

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

    /**
     * Dispatches a touch drag through the activity window's `decorView` using window coordinates
     * translated from [pullLayout]-local `(startX, startY) -> (endX, endY)`.
     */
    private fun dispatchWindowDrag(
        instrumentation: Instrumentation,
        activity: ReaderActivity,
        pullLayout: ChapterPullLayout,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        steps: Int = 12,
        stepDurationMs: Long = 14L,
        cancelAtEnd: Boolean = false,
    ) {
        var offsetX = 0f
        var offsetY = 0f
        onMain(instrumentation) {
            val decorLoc = IntArray(2)
            val pullLoc = IntArray(2)
            activity.window.decorView.getLocationInWindow(decorLoc)
            pullLayout.getLocationInWindow(pullLoc)
            offsetX = (pullLoc[0] - decorLoc[0]).toFloat()
            offsetY = (pullLoc[1] - decorLoc[1]).toFloat()
        }
        dispatchDrag(
            instrumentation = instrumentation,
            target = activity.window.decorView,
            startX = offsetX + startX,
            startY = offsetY + startY,
            endX = offsetX + endX,
            endY = offsetY + endY,
            steps = steps,
            stepDurationMs = stepDurationMs,
            cancelAtEnd = cancelAtEnd,
        )
    }

    /**
     * Isolates `reader_server` SharedPreferences so running immediately after
     * `ReaderServerInstrumentedTests` (or any remote server test) without `pm clear`
     * never leaks a stale remote endpoint into offline chapter playback.
     */
    internal fun withIsolatedReaderServerPrefs(context: Context, block: () -> Unit) {
        val rawPrefs = context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)
        val savedSnapshot = HashMap<String, Any?>(rawPrefs.all)
        check(rawPrefs.edit().clear().commit()) { "Failed to clear reader_server SharedPreferences for isolation" }
        try {
            block()
        } finally {
            val editor = rawPrefs.edit().clear()
            for ((key, value) in savedSnapshot) {
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> @Suppress("UNCHECKED_CAST") editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            editor.commit()
        }
    }

    private fun hasHorizontallyScrollableDescendant(view: View): Boolean =
        descendants(view).any { v ->
            v.visibility == View.VISIBLE &&
                (v is HorizontalScrollView || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1))
        }

    /**
     * Diagnostic helper: returns a description of the deepest visible view at [pullLayout]-local `(x, y)`
     * and whether any view along the hit chain can scroll horizontally.
     */
    private fun describeHitViewAt(pullLayout: ChapterPullLayout, listView: ListView, x: Float, y: Float): String {
        val pullLoc = IntArray(2)
        val listLoc = IntArray(2)
        pullLayout.getLocationInWindow(pullLoc)
        listView.getLocationInWindow(listLoc)
        val chain = mutableListOf<String>()
        var current: View = listView
        var cx = x - (listLoc[0] - pullLoc[0])
        var cy = y - (listLoc[1] - pullLoc[1])
        while (true) {
            val canRight = current.canScrollHorizontally(1)
            val canLeft = current.canScrollHorizontally(-1)
            chain.add("${current.javaClass.simpleName}(w=${current.width},h=${current.height},canH+=$canRight,canH-=$canLeft)")
            if (current !is ViewGroup) break
            var next: View? = null
            var nextX = 0f
            var nextY = 0f
            for (i in current.childCount - 1 downTo 0) {
                val child = current.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val tx = cx + current.scrollX - child.left
                val ty = cy + current.scrollY - child.top
                if (tx >= 0f && tx < child.width && ty >= 0f && ty < child.height) {
                    next = child
                    nextX = tx
                    nextY = ty
                    break
                }
            }
            if (next == null) break
            current = next
            cx = nextX
            cy = nextY
        }
        return chain.joinToString(" -> ")
    }

    /**
     * Finds the vertical center (in [pullLayout]-local coordinates) of a visible, non-horizontally-scrollable
     * prose row inside [listView], ensuring horizontal chapter swipe gestures are not sent over a wide
     * 2D `HorizontalScrollView` table row (HolosReader #313).
     */
    private fun findProseRowCenterY(pullLayout: ChapterPullLayout, listView: ListView): Float {
        val pullLoc = IntArray(2)
        pullLayout.getLocationInWindow(pullLoc)
        val pullTop = pullLoc[1]
        val pullBottom = pullTop + pullLayout.height
        val marginPx = (pullLayout.height * 0.08f).coerceAtLeast(16f)

        var bestY: Float? = null
        var bestSpan = -1f
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE || child.height <= 0) continue
            if (hasHorizontallyScrollableDescendant(child)) continue
            val hasProseText = descendants(child)
                .filterIsInstance<TextView>()
                .any { it.visibility == View.VISIBLE && it.text.isNotBlank() }
            if (!hasProseText) continue

            val childLoc = IntArray(2)
            child.getLocationInWindow(childLoc)
            val visTop = maxOf(childLoc[1], pullTop)
            val visBottom = minOf(childLoc[1] + child.height, pullBottom)
            val visHeight = (visBottom - visTop).toFloat()
            if (visHeight < 20f) continue
            val localCenterY = ((visTop + visBottom) * 0.5f) - pullTop
            if (localCenterY < marginPx || localCenterY > pullLayout.height - marginPx) continue
            if (visHeight > bestSpan) {
                bestSpan = visHeight
                bestY = localCenterY
            }
        }
        return checkNotNull(bestY) {
            "No visible non-horizontally-scrollable prose row found in ListView (children=${listView.childCount}, pullH=${pullLayout.height})"
        }
    }

    private fun findVisibleHorizontallyScrollableTable(
        pullLayout: ChapterPullLayout,
        listView: ListView,
    ): Pair<HorizontalScrollView, Float>? {
        val pullLoc = IntArray(2)
        pullLayout.getLocationInWindow(pullLoc)
        val pullTop = pullLoc[1]
        val pullBottom = pullTop + pullLayout.height
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE) continue
            val hsv = descendants(child)
                .filterIsInstance<HorizontalScrollView>()
                .firstOrNull { it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 && it.canScrollHorizontally(1) }
                ?: continue
            val hsvLoc = IntArray(2)
            hsv.getLocationInWindow(hsvLoc)
            val visTop = maxOf(hsvLoc[1], pullTop)
            val visBottom = minOf(hsvLoc[1] + hsv.height, pullBottom)
            if (visBottom - visTop < 20) continue
            val localCenterY = ((visTop + visBottom) * 0.5f) - pullTop
            return hsv to localCenterY
        }
        return null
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
    fun verifyPersistedControlsAndSwipeCoexistence(instrumentation: Instrumentation) =
        withIsolatedReaderServerPrefs(instrumentation.targetContext) {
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

    private fun writeSyntheticEpubBytes(file: File, entries: Map<String, ByteArray>) {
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
                zos.write(content)
                zos.closeEntry()
            }
        }
    }

    /** Minimal valid 1x1 PNG bytes for inline figure testing. */
    private val tinyPngBytes: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
        0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
        0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(),
        0x00, 0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
        0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
        0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
    )

    internal fun seedOfflineChapterWav(
        context: Context,
        db: BookDatabase,
        book: BookRecord,
        epubFile: File,
        chapterIndex: Int,
        prefs: ReaderPreferences,
        sampleRate: Int = 24_000,
        samplesPerBlock: Int = 36_000, // 1.5s per speakable block
    ): File {
        val spineItem = checkNotNull(db.getSpineItem(book.id, chapterIndex)) {
            "Missing spine item for chapter $chapterIndex"
        }
        val parsed = ZipFile(epubFile).use { z ->
            EpubStreamingParser.parseChapterWithAnchors(z, spineItem)
        }
        val speakableIds = NarrationPlan.spokenBlockIds(parsed.blocks)
        check(speakableIds.size >= 3) { "Need >=3 speakable blocks for queued narration verification; got ${speakableIds.size}" }

        val targetWav = TtsPlaybackController.offlineChapterFile(context, book.id, chapterIndex, prefs, parsed.blocks)
        targetWav.parentFile?.mkdirs()
        val tmpWav = File(targetWav.path + ".part")
        val totalSamples = speakableIds.size.toLong() * samplesPerBlock.toLong()
        val dataBytes = totalSamples * 2L

        val entries = mutableListOf<OfflineAudioCache.BlockEntry>()
        FileOutputStream(tmpWav).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt((36L + dataBytes).toInt())
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(1) // mono
                putInt(sampleRate)
                putInt(sampleRate * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes.toInt())
            }
            fos.write(header.array())

            val blockBytes = ByteArray(samplesPerBlock * 2)
            val bb = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in 0 until samplesPerBlock) {
                val sample = (sin(2.0 * PI * 220.0 * s / sampleRate) * 2400.0).toInt().toShort()
                bb.putShort(sample)
            }
            var offset = 0L
            for (blkId in speakableIds) {
                entries.add(OfflineAudioCache.BlockEntry(blkId, offset, samplesPerBlock.toLong()))
                fos.write(blockBytes)
                offset += samplesPerBlock.toLong()
            }
        }
        OfflineAudioCache.publishAtomically(
            tmpWav = tmpWav,
            entries = entries,
            sampleRate = sampleRate,
            dataBytes = dataBytes,
            targetWav = targetWav,
            contentDigest = com.holos.reader.tts.AudioCacheRecipe.chapterContentDigest(parsed.blocks).takeIf { it.isNotEmpty() },
        )
        check(OfflineAudioCache.validate(targetWav, speakableIds) != null) {
            "Seeded offline WAV failed validation for chapter $chapterIndex"
        }
        return targetWav
    }

    internal fun deleteOfflineCacheFiles(wavFile: File) {
        wavFile.delete()
        OfflineAudioCache.indexFileFor(wavFile).delete()
        OfflineAudioCache.readyFileFor(wavFile).delete()
        OfflineAudioCache.timingSidecarFileFor(wavFile).delete()
    }

    private fun logSnapshot(
        label: String,
        before: ReaderActivity.GestureDiagnosticSnapshot,
        after: ReaderActivity.GestureDiagnosticSnapshot,
    ) {
        Log.i(
            "B03_TELEMETRY",
            "$label | BEFORE(ch=${before.chapterIndex},blk=${before.viewportBlockIndex},saved=${before.savedChapterIndex}:${before.savedBlockIndex}," +
                "play=${before.isPlaying},paused=${before.isPaused},gen=${before.narrationGeneration},queued=${before.queuedNextBlock}," +
                "frames=${before.consumedFrames},commits=${before.chapterCommitCount},starts=${before.playbackStartCount}) -> " +
                "AFTER(ch=${after.chapterIndex},blk=${after.viewportBlockIndex},saved=${after.savedChapterIndex}:${after.savedBlockIndex}," +
                "play=${after.isPlaying},paused=${after.isPaused},gen=${after.narrationGeneration},queued=${after.queuedNextBlock}," +
                "frames=${after.consumedFrames},commits=${after.chapterCommitCount},starts=${after.playbackStartCount})",
        )
    }

    /**
     * Comprehensive #173 closure matrix (B03):
     * - Portrait AND Landscape:
     *   - Fullscreen clock/battery status overlay layout check (200% font scale safe)
     *   - Cancelled & committed swipes with TTS paused (after real playback start + pause)
     *   - Cancelled & committed swipes with TTS actively playing (after actual positive consumed frames > 0)
     *   - Captures visible chapter/block, saved locator, narration generation, queued next block,
     *     and first/last consumed frames before & after; verifies cancelled/intercepted gestures
     *     preserve location & queue and committed gestures follow navigation/resume policy exactly once.
     * - Coexistence:
     *   - Scrollable table/figure (`HorizontalScrollView` descendant inside `blocksListView`)
     *   - Inline note (`noteref` tap opens inline note dialog cleanly)
     *   - Vertical chapter pull at top edge
     *   - Edge-back exclusion while TTS is active
     *   - First/last chapter boundaries
     *   - Active TalkBack alternative actions (`ACTION_NEXT_CHAPTER_ID` / `ACTION_PREVIOUS_CHAPTER_ID`)
     *   - RTL reading order (left-to-right = NEXT, right-to-left = PREVIOUS)
     */
    fun verifyLandscapeNarrationAndGestureMatrix(instrumentation: Instrumentation) =
        withIsolatedReaderServerPrefs(instrumentation.targetContext) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val db = BookDatabase(target)

        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                instrumentation.uiAutomation.grantRuntimePermission(
                    target.packageName,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                )
            }
        }

        val origSwipe = prefs.chapterSwipeEnabled
        val origOverlay = prefs.fullscreenStatusOverlayEnabled
        val origFullscreen = prefs.fullscreenMode
        val origShowFooter = prefs.showFooter
        val origFooterHidden = prefs.footerTapHidden
        val origReduceMotion = prefs.reduceMotionEnabled
        val origOrientation = prefs.screenOrientation

        val ltrEpub = File(target.cacheDir, "b03-landscape-tts-fixture.epub")
        val rtlEpub = File(target.cacheDir, "b03-rtl-fixture.epub")
        var ltrBook: BookRecord? = null
        var rtlBook: BookRecord? = null
        var readerActivity: ReaderActivity? = null
        var rtlActivity: ReaderActivity? = null
        val seededWavs = mutableListOf<File>()

        try {
            prefs.chapterSwipeEnabled = true
            prefs.fullscreenStatusOverlayEnabled = true
            prefs.fullscreenMode = true
            prefs.showFooter = true
            prefs.footerTapHidden = false
            prefs.reduceMotionEnabled = true
            prefs.screenOrientation = "SYSTEM"

            val container = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="EPUB/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent()

            val ltrOpf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:b03-landscape-tts-fixture</dc:identifier>
                    <dc:title>B03 Landscape TTS Fixture</dc:title>
                    <dc:creator>Holos Test</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch0" href="text/ch0.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="fig1" href="images/fig.png" media-type="image/png"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch0"/>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
            """.trimIndent()

            fun richChapterHtml(marker: String): String = buildString {
                append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>""")
                append("<h1>$marker</h1>")
                append("""<p>$marker intro paragraph with inline footnote reference <a epub:type="noteref" href="#fn1">[1]</a> and readable prose.</p>""")
                append("""<table><tr><th>Metric</th><th>Portrait</th><th>Landscape</th></tr><tr><td>Swipe</td><td>Verified</td><td>Verified</td></tr></table>""")
                append("""<figure><img src="../images/fig.png" alt="$marker synthetic illustration"/></figure>""")
                repeat(16) { idx ->
                    append("<p>$marker body paragraph $idx with sufficient words for narration playback, word alignment, and vertical scrolling across viewports.</p>")
                }
                append("""<aside epub:type="footnote" id="fn1"><p>$marker footnote preview text verified inline.</p></aside>""")
                append("</body></html>")
            }

            writeSyntheticEpubBytes(
                ltrEpub,
                mapOf(
                    "META-INF/container.xml" to container.toByteArray(Charsets.UTF_8),
                    "EPUB/content.opf" to ltrOpf.toByteArray(Charsets.UTF_8),
                    "EPUB/text/ch0.xhtml" to richChapterHtml("B03_CH_ZERO").toByteArray(Charsets.UTF_8),
                    "EPUB/text/ch1.xhtml" to richChapterHtml("B03_CH_ONE").toByteArray(Charsets.UTF_8),
                    "EPUB/text/ch2.xhtml" to richChapterHtml("B03_CH_TWO").toByteArray(Charsets.UTF_8),
                    "EPUB/images/fig.png" to tinyPngBytes,
                ),
            )

            ltrBook = db.importFromUri(android.net.Uri.fromFile(ltrEpub), ltrEpub.name)
            val book = checkNotNull(ltrBook)
            for (ch in 0..2) {
                seededWavs.add(seedOfflineChapterWav(target, db, book, ltrEpub, ch, prefs))
            }

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            readerActivity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(readerActivity)

            waitUntil(diag = { visibleFirstBlockText(reader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("B03_CH_ZERO")
                }
                ok
            }

            // Hide chrome so fullscreen clock/battery status overlay is active in both orientations
            onMain(instrumentation) {
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                val firstChild = checkNotNull(listView.getChildAt(0))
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

            fun captureSnap(): ReaderActivity.GestureDiagnosticSnapshot {
                lateinit var snap: ReaderActivity.GestureDiagnosticSnapshot
                onMain(instrumentation) { snap = reader.captureGestureDiagnosticSnapshot() }
                return snap
            }

            fun verifyOverlayLayout(orientationLabel: String) {
                onMain(instrumentation) {
                    val statusTv = checkNotNull(reader.window.decorView.findViewWithTag<TextView>("reader_fullscreen_status_overlay"))
                    val footerTv = checkNotNull(reader.window.decorView.findViewWithTag<TextView>("reader_footer_counter"))
                    val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                    check(statusTv.visibility == View.VISIBLE) { "$orientationLabel: overlay not VISIBLE" }
                    check(statusTv.text.toString().isNotBlank()) { "$orientationLabel: overlay text blank" }
                    check(!statusTv.contentDescription.isNullOrBlank()) { "$orientationLabel: overlay contentDescription blank" }
                    val statusLoc = IntArray(2)
                    val footerLoc = IntArray(2)
                    val listLoc = IntArray(2)
                    statusTv.getLocationOnScreen(statusLoc)
                    footerTv.getLocationOnScreen(footerLoc)
                    listView.getLocationOnScreen(listLoc)
                    check(statusLoc[1] >= listLoc[1] + listView.height - 2) {
                        "$orientationLabel: overlay overlaps text statusTop=${statusLoc[1]}, listBottom=${listLoc[1] + listView.height}"
                    }
                    check(statusLoc[0] + statusTv.width <= footerLoc[0] + 2) {
                        "$orientationLabel: overlay overlaps footer statusRight=${statusLoc[0] + statusTv.width}, footerLeft=${footerLoc[0]}"
                    }
                }
            }

            fun pullLayoutMetrics(): Triple<ChapterPullLayout, Int, Int> {
                lateinit var layout: ChapterPullLayout
                var w = 0
                var h = 0
                onMain(instrumentation) {
                    layout = checkNotNull(reader.window.decorView.findViewWithTag("reader_chapter_pull_layout"))
                    w = layout.width
                    h = layout.height
                }
                return Triple(layout, w, h)
            }

            fun startAndAwaitPositivePlayback(minFrames: Long = 2_000L): ReaderActivity.GestureDiagnosticSnapshot {
                onMain(instrumentation) { reader.startPlaybackForTest(0) }
                waitUntil(timeoutMs = 10_000L, diag = { captureSnap().toString() }) {
                    val s = captureSnap()
                    s.isPlaying && !s.isPaused && s.consumedFrames >= minFrames && s.queuedNextBlock >= 0
                }
                return captureSnap()
            }

            fun runOrientationSuite(orientationLabel: String, requestedOrient: Int, expectLandscape: Boolean) {
                onMain(instrumentation) { reader.requestedOrientation = requestedOrient }
                waitUntil(timeoutMs = 8_000L, diag = {
                    val (_, w, h) = pullLayoutMetrics()
                    "$orientationLabel layout=${w}x${h}"
                }) {
                    val (_, w, h) = pullLayoutMetrics()
                    if (expectLandscape) w > h && w > 400 else h > w && h > 400
                }
                SystemClock.sleep(200L)
                verifyOverlayLayout(orientationLabel)

                val (pullLayout, w, h) = pullLayoutMetrics()

                fun currentProseY(): Float {
                    var y = h * 0.50f
                    onMain(instrumentation) {
                        val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                        y = findProseRowCenterY(pullLayout, listView)
                    }
                    return y
                }

                // Ensure we start at Ch 0 for deterministic forward/backward transitions
                if (captureSnap().chapterIndex != 0) {
                    onMain(instrumentation) { reader.stopPlaybackForTest() }
                    while (captureSnap().chapterIndex > 0) {
                        val targetCh = captureSnap().chapterIndex - 1
                        val resetY = currentProseY()
                        dispatchDrag(instrumentation, pullLayout, w * 0.22f, resetY, w * 0.78f, resetY)
                        waitUntil { captureSnap().chapterIndex == targetCh }
                    }
                }

                // Log exact hit-test at (w*0.78, h*0.50) and explicitly verify that swiping over the wide
                // 2D HorizontalScrollView table does NOT accidentally flip the chapter (HolosReader #313).
                var wideTablePair: Pair<HorizontalScrollView, Float>? = null
                var fontScaleNow = 1f
                onMain(instrumentation) {
                    fontScaleNow = reader.resources.configuration.fontScale
                    val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                    val midHit = describeHitViewAt(pullLayout, listView, w * 0.78f, h * 0.50f)
                    Log.i("B03_TELEMETRY", "$orientationLabel/MID_HIT(fontScale=$fontScaleNow,w=$w,h=$h) | $midHit")
                    wideTablePair = findVisibleHorizontallyScrollableTable(pullLayout, listView)
                }
                if (!expectLandscape && fontScaleNow >= 1.9f) {
                    check(wideTablePair != null) {
                        "$orientationLabel at font_scale=$fontScaleNow expected 3-column richChapterHtml table to be horizontally scrollable"
                    }
                }
                wideTablePair?.let { (tableHsv, tableY) ->
                    fun resetTableHorizontalScroll(hsv: HorizontalScrollView) {
                        // Abort any active OverScroller fling/springback before resetting scrollX;
                        // HorizontalScrollView.scrollTo() alone leaves mScroller running across frames.
                        onMain(instrumentation) {
                            val t = SystemClock.uptimeMillis()
                            val cx = (hsv.width * 0.5f).coerceAtLeast(1f)
                            val cy = (hsv.height * 0.5f).coerceAtLeast(1f)
                            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, cx, cy, 0)
                            val cancel = MotionEvent.obtain(t, t + 1L, MotionEvent.ACTION_CANCEL, cx, cy, 0)
                            hsv.dispatchTouchEvent(down)
                            hsv.dispatchTouchEvent(cancel)
                            down.recycle()
                            cancel.recycle()
                            hsv.scrollTo(0, 0)
                        }
                        waitUntil(timeoutMs = 2_000L, diag = { "hsv.scrollX=${hsv.scrollX}" }) {
                            var settledAtZero = false
                            onMain(instrumentation) {
                                if (hsv.scrollX != 0) hsv.scrollTo(0, 0)
                                settledAtZero = hsv.scrollX == 0 && hsv.canScrollHorizontally(1)
                            }
                            settledAtZero
                        }
                        SystemClock.sleep(40L)
                        var stillZero = false
                        onMain(instrumentation) {
                            stillZero = hsv.scrollX == 0 && hsv.canScrollHorizontally(1)
                        }
                        check(stillZero) { "HorizontalScrollView did not remain settled at scrollX=0 before drag" }
                    }

                    resetTableHorizontalScroll(tableHsv)
                    val beforeDirect = captureSnap()
                    dispatchDrag(instrumentation, pullLayout, w * 0.78f, tableY, w * 0.22f, tableY)
                    SystemClock.sleep(200L)
                    val afterDirect = captureSnap()
                    var directScrollX = 0
                    onMain(instrumentation) { directScrollX = tableHsv.scrollX }
                    logSnapshot("$orientationLabel/WIDE_TABLE_DIRECT_YIELD", beforeDirect, afterDirect)
                    check(directScrollX > 0) {
                        "$orientationLabel direct drag over wide table did not scroll HorizontalScrollView (scrollX=$directScrollX)"
                    }
                    check(afterDirect.chapterIndex == beforeDirect.chapterIndex &&
                        afterDirect.savedChapterIndex == beforeDirect.savedChapterIndex &&
                        afterDirect.savedBlockIndex == beforeDirect.savedBlockIndex &&
                        afterDirect.chapterCommitCount == beforeDirect.chapterCommitCount) {
                        "$orientationLabel direct drag over wide table accidentally flipped chapter: $beforeDirect -> $afterDirect"
                    }

                    resetTableHorizontalScroll(tableHsv)
                    val beforeWindow = captureSnap()
                    dispatchWindowDrag(instrumentation, reader, pullLayout, w * 0.78f, tableY, w * 0.22f, tableY)
                    SystemClock.sleep(200L)
                    val afterWindow = captureSnap()
                    var windowScrollX = 0
                    onMain(instrumentation) { windowScrollX = tableHsv.scrollX }
                    logSnapshot("$orientationLabel/WIDE_TABLE_WINDOW_YIELD", beforeWindow, afterWindow)
                    check(windowScrollX > 0) {
                        "$orientationLabel window drag over wide table did not scroll HorizontalScrollView (scrollX=$windowScrollX)"
                    }
                    check(afterWindow.chapterIndex == beforeWindow.chapterIndex &&
                        afterWindow.savedChapterIndex == beforeWindow.savedChapterIndex &&
                        afterWindow.savedBlockIndex == beforeWindow.savedBlockIndex &&
                        afterWindow.chapterCommitCount == beforeWindow.chapterCommitCount) {
                        "$orientationLabel window drag over wide table accidentally flipped chapter: $beforeWindow -> $afterWindow"
                    }

                    // Table boundary negative control: once scrolled to the right edge (no horizontal scroll left),
                    // dragging past the boundary commits the next chapter (1 commit), then returns to Ch 0.
                    waitUntil(timeoutMs = 2_000L) {
                        var atBoundary = false
                        onMain(instrumentation) {
                            val maxScroll = ((tableHsv.getChildAt(0)?.width ?: 0) - tableHsv.width).coerceAtLeast(0)
                            if (tableHsv.scrollX < maxScroll) tableHsv.scrollTo(maxScroll, 0)
                            atBoundary = !tableHsv.canScrollHorizontally(1)
                        }
                        atBoundary
                    }
                    val beforeBoundary = captureSnap()
                    dispatchWindowDrag(instrumentation, reader, pullLayout, w * 0.78f, tableY, w * 0.22f, tableY)
                    waitUntil(timeoutMs = 8_000L, diag = { captureSnap().toString() }) {
                        captureSnap().chapterIndex == beforeBoundary.chapterIndex + 1
                    }
                    val afterBoundary = captureSnap()
                    logSnapshot("$orientationLabel/WIDE_TABLE_BOUNDARY_COMMIT", beforeBoundary, afterBoundary)
                    check(afterBoundary.chapterCommitCount == beforeBoundary.chapterCommitCount + 1) {
                        "$orientationLabel table boundary swipe expected 1 chapter commit: $beforeBoundary -> $afterBoundary"
                    }
                    val resetY = currentProseY()
                    dispatchDrag(instrumentation, pullLayout, w * 0.22f, resetY, w * 0.78f, resetY)
                    waitUntil(timeoutMs = 8_000L, diag = { captureSnap().toString() }) {
                        captureSnap().chapterIndex == 0
                    }
                }

                // 1) TTS PAUSED: start playback to get positive frames & queued block, then pause
                startAndAwaitPositivePlayback()
                onMain(instrumentation) { reader.pausePlaybackForTest() }
                waitUntil(timeoutMs = 5_000L, diag = { captureSnap().toString() }) {
                    val s = captureSnap()
                    s.isPlaying && s.isPaused
                }
                SystemClock.sleep(180L)
                val pausedBeforeCancel = captureSnap()
                check(pausedBeforeCancel.consumedFrames > 0L) {
                    "$orientationLabel paused-cancel: expected positive consumedFrames before pause, got $pausedBeforeCancel"
                }

                // 1a) Cancelled swipe while TTS paused (over prose row)
                val proseY0 = currentProseY()
                dispatchDrag(instrumentation, pullLayout, w * 0.78f, proseY0, w * 0.22f, proseY0, cancelAtEnd = true)
                SystemClock.sleep(260L)
                val pausedAfterCancel = captureSnap()
                logSnapshot("$orientationLabel/TTS_PAUSED/CANCEL", pausedBeforeCancel, pausedAfterCancel)
                check(pausedAfterCancel.chapterIndex == pausedBeforeCancel.chapterIndex) {
                    "$orientationLabel paused-cancel changed chapter: $pausedBeforeCancel -> $pausedAfterCancel"
                }
                check(pausedAfterCancel.viewportBlockIndex == pausedBeforeCancel.viewportBlockIndex) {
                    "$orientationLabel paused-cancel changed viewportBlock"
                }
                check(pausedAfterCancel.savedChapterIndex == pausedBeforeCancel.savedChapterIndex &&
                    pausedAfterCancel.savedBlockIndex == pausedBeforeCancel.savedBlockIndex) {
                    "$orientationLabel paused-cancel changed saved locator"
                }
                check(pausedAfterCancel.narrationGeneration == pausedBeforeCancel.narrationGeneration) {
                    "$orientationLabel paused-cancel changed narrationGeneration"
                }
                check(pausedAfterCancel.queuedNextBlock == pausedBeforeCancel.queuedNextBlock) {
                    "$orientationLabel paused-cancel changed queuedNextBlock"
                }
                check(pausedAfterCancel.consumedFrames == pausedBeforeCancel.consumedFrames) {
                    "$orientationLabel paused-cancel moved paused consumedFrames"
                }
                check(pausedAfterCancel.isPlaying && pausedAfterCancel.isPaused) {
                    "$orientationLabel paused-cancel disturbed paused TTS state"
                }
                check(pausedAfterCancel.chapterCommitCount == pausedBeforeCancel.chapterCommitCount &&
                    pausedAfterCancel.playbackStartCount == pausedBeforeCancel.playbackStartCount) {
                    "$orientationLabel paused-cancel triggered unexpected commit/start"
                }

                // 1b) Committed real window-level swipe while TTS paused: Ch 0 -> Ch 1, stays paused/stopped (no auto-play)
                val pausedBeforeCommit = captureSnap()
                dispatchWindowDrag(instrumentation, reader, pullLayout, w * 0.78f, proseY0, w * 0.22f, proseY0)
                waitUntil(timeoutMs = 8_000L, diag = { captureSnap().toString() }) {
                    captureSnap().chapterIndex == 1
                }
                SystemClock.sleep(250L)
                val pausedAfterCommit = captureSnap()
                logSnapshot("$orientationLabel/TTS_PAUSED/WINDOW_COMMIT", pausedBeforeCommit, pausedAfterCommit)
                check(pausedAfterCommit.chapterIndex == 1 && pausedAfterCommit.savedChapterIndex == 1 && pausedAfterCommit.savedBlockIndex == 0) {
                    "$orientationLabel paused-commit did not update chapter/saved locator: $pausedAfterCommit"
                }
                check(pausedAfterCommit.chapterCommitCount == pausedBeforeCommit.chapterCommitCount + 1) {
                    "$orientationLabel paused-commit expected exactly 1 chapter commit: before=${pausedBeforeCommit.chapterCommitCount}, after=${pausedAfterCommit.chapterCommitCount}"
                }
                check(pausedAfterCommit.playbackStartCount == pausedBeforeCommit.playbackStartCount && !pausedAfterCommit.isPlaying) {
                    "$orientationLabel paused-commit unexpectedly resumed TTS: $pausedAfterCommit"
                }

                // 2) TTS ACTIVE (positive playback progress): start playback on Ch 1, wait for consumedFrames > 0
                val activeBeforeCancel = startAndAwaitPositivePlayback()
                check(activeBeforeCancel.chapterIndex == 1 && activeBeforeCancel.consumedFrames > 0L && activeBeforeCancel.queuedNextBlock >= 0) {
                    "$orientationLabel active-cancel precondition failed: $activeBeforeCancel"
                }

                // 2a) Cancelled swipe while TTS actively playing (over prose row)
                val proseY1 = currentProseY()
                dispatchDrag(instrumentation, pullLayout, w * 0.78f, proseY1, w * 0.22f, proseY1, cancelAtEnd = true)
                SystemClock.sleep(300L)
                val activeAfterCancel = captureSnap()
                logSnapshot("$orientationLabel/TTS_ACTIVE/CANCEL", activeBeforeCancel, activeAfterCancel)
                check(activeAfterCancel.chapterIndex == activeBeforeCancel.chapterIndex &&
                    activeAfterCancel.savedChapterIndex == activeBeforeCancel.savedChapterIndex) {
                    "$orientationLabel active-cancel changed chapter/saved locator: $activeAfterCancel"
                }
                check(activeAfterCancel.narrationGeneration == activeBeforeCancel.narrationGeneration) {
                    "$orientationLabel active-cancel changed narrationGeneration: $activeBeforeCancel -> $activeAfterCancel"
                }
                check(activeAfterCancel.isPlaying && !activeAfterCancel.isPaused) {
                    "$orientationLabel active-cancel stopped active playback: $activeAfterCancel"
                }
                check(activeAfterCancel.consumedFrames >= activeBeforeCancel.consumedFrames && activeAfterCancel.consumedFrames > 0L) {
                    "$orientationLabel active-cancel regressed consumedFrames: $activeBeforeCancel -> $activeAfterCancel"
                }
                check(activeAfterCancel.chapterCommitCount == activeBeforeCancel.chapterCommitCount &&
                    activeAfterCancel.playbackStartCount == activeBeforeCancel.playbackStartCount) {
                    "$orientationLabel active-cancel triggered unexpected commit/start"
                }

                // 2b) Committed swipe while TTS actively playing: Ch 1 -> Ch 2, resumes narration exactly once with positive frames
                val activeBeforeCommit = captureSnap()
                dispatchDrag(instrumentation, pullLayout, w * 0.78f, proseY1, w * 0.22f, proseY1)
                waitUntil(timeoutMs = 10_000L, diag = { captureSnap().toString() }) {
                    val s = captureSnap()
                    s.chapterIndex == 2 && s.isPlaying && !s.isPaused && s.consumedFrames >= 2_000L
                }
                val activeAfterCommit = captureSnap()
                logSnapshot("$orientationLabel/TTS_ACTIVE/COMMIT", activeBeforeCommit, activeAfterCommit)
                check(activeAfterCommit.chapterIndex == 2 && activeAfterCommit.savedChapterIndex == 2) {
                    "$orientationLabel active-commit chapter/locator mismatch: $activeAfterCommit"
                }
                check(activeAfterCommit.chapterCommitCount == activeBeforeCommit.chapterCommitCount + 1) {
                    "$orientationLabel active-commit expected exactly 1 chapter commit"
                }
                check(activeAfterCommit.playbackStartCount == activeBeforeCommit.playbackStartCount + 1) {
                    "$orientationLabel active-commit expected exactly 1 playback restart"
                }
                check(activeAfterCommit.narrationGeneration > activeBeforeCommit.narrationGeneration) {
                    "$orientationLabel active-commit did not advance narrationGeneration"
                }
                check(activeAfterCommit.consumedFrames > 0L) {
                    "$orientationLabel active-commit did not advance new chapter consumedFrames"
                }

                // 2c) Edge-back exclusion while TTS is active: drag from left edge x=10px must NOT navigate back to Ch 1
                val proseY2 = currentProseY()
                val edgeBefore = captureSnap()
                dispatchDrag(instrumentation, pullLayout, 10f, proseY2, w * 0.78f, proseY2)
                SystemClock.sleep(250L)
                val edgeAfter = captureSnap()
                logSnapshot("$orientationLabel/TTS_ACTIVE/EDGE_BACK", edgeBefore, edgeAfter)
                check(edgeAfter.chapterIndex == 2 && edgeAfter.narrationGeneration == edgeBefore.narrationGeneration &&
                    edgeAfter.chapterCommitCount == edgeBefore.chapterCommitCount &&
                    edgeAfter.playbackStartCount == edgeBefore.playbackStartCount) {
                    "$orientationLabel edge-back disturbed chapter or active TTS: $edgeBefore -> $edgeAfter"
                }

                // 2d) Last-chapter boundary guard while TTS active: swipe NEXT on Ch 2 stays on Ch 2
                val lastBefore = captureSnap()
                dispatchDrag(instrumentation, pullLayout, w * 0.78f, proseY2, w * 0.22f, proseY2)
                SystemClock.sleep(250L)
                val lastAfter = captureSnap()
                check(lastAfter.chapterIndex == 2 && lastAfter.narrationGeneration == lastBefore.narrationGeneration) {
                    "$orientationLabel last-chapter boundary guard failed: $lastBefore -> $lastAfter"
                }

                onMain(instrumentation) { reader.stopPlaybackForTest() }
            }

            // Execute full suite in PORTRAIT, then in LANDSCAPE
            runOrientationSuite("PORTRAIT", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, expectLandscape = false)
            runOrientationSuite("LANDSCAPE", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, expectLandscape = true)

            // Return to Portrait for remaining coexistence checks
            onMain(instrumentation) { reader.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            waitUntil {
                val (_, w, h) = pullLayoutMetrics()
                h > w && h > 400
            }
            SystemClock.sleep(180L)

            val (pullLayout, w, h) = pullLayoutMetrics()

            // Navigate to Ch 1 via TalkBack alternative action (PREVIOUS from Ch 2 -> Ch 1)
            onMain(instrumentation) {
                val node = AccessibilityNodeInfo.obtain()
                try {
                    pullLayout.onInitializeAccessibilityNodeInfo(node)
                    val actionIds = node.actionList.map { it.id }
                    check(ChapterPullLayout.ACTION_PREVIOUS_CHAPTER_ID in actionIds) {
                        "TalkBack ACTION_PREVIOUS_CHAPTER_ID missing on Ch 2: $actionIds"
                    }
                    check(ChapterPullLayout.ACTION_NEXT_CHAPTER_ID !in actionIds) {
                        "TalkBack ACTION_NEXT_CHAPTER_ID should not be advertised on last chapter"
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }
            val tbBefore = captureSnap()
            var tbHandled = false
            onMain(instrumentation) {
                tbHandled = pullLayout.performAccessibilityAction(ChapterPullLayout.ACTION_PREVIOUS_CHAPTER_ID, null)
            }
            check(tbHandled) { "TalkBack ACTION_PREVIOUS_CHAPTER_ID returned false on Ch 2" }
            waitUntil { captureSnap().chapterIndex == 1 }
            val tbAfter = captureSnap()
            logSnapshot("TALKBACK_PREV_ACTION", tbBefore, tbAfter)
            check(tbAfter.chapterCommitCount == tbBefore.chapterCommitCount + 1) {
                "TalkBack action expected exactly 1 chapter commit"
            }

            // Verify both TalkBack actions advertised on middle chapter (Ch 1)
            onMain(instrumentation) {
                val node = AccessibilityNodeInfo.obtain()
                try {
                    pullLayout.onInitializeAccessibilityNodeInfo(node)
                    val actionIds = node.actionList.map { it.id }
                    check(ChapterPullLayout.ACTION_PREVIOUS_CHAPTER_ID in actionIds &&
                        ChapterPullLayout.ACTION_NEXT_CHAPTER_ID in actionIds) {
                        "TalkBack actions missing on middle chapter Ch 1: $actionIds"
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }

            // Scrollable table/figure coexistence: attach wide HorizontalScrollView header inside blocksListView while TTS active
            var tableScrollRef: HorizontalScrollView? = null
            onMain(instrumentation) {
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                val hsv = HorizontalScrollView(reader).apply {
                    tag = "b03_wide_table_figure_scroll"
                    val wide = TextView(reader).apply {
                        text = "WIDE_TABLE_FIGURE_ROW ".repeat(40)
                        setSingleLine(true)
                        minWidth = w * 3
                        minHeight = (72 * resources.displayMetrics.density).toInt()
                    }
                    addView(wide, ViewGroup.LayoutParams(w * 3, (72 * resources.displayMetrics.density).toInt()))
                }
                listView.addHeaderView(hsv, null, false)
                listView.setSelection(0)
                tableScrollRef = hsv
            }
            waitUntil {
                var ready = false
                onMain(instrumentation) {
                    val hsv = tableScrollRef
                    ready = hsv != null && hsv.width > 0 && hsv.height > 0 && hsv.canScrollHorizontally(1)
                }
                ready
            }
            val tableBefore = startAndAwaitPositivePlayback()
            var tableCenterY = 0f
            onMain(instrumentation) {
                val hsv = checkNotNull(tableScrollRef)
                val pullLoc = IntArray(2)
                val hsvLoc = IntArray(2)
                pullLayout.getLocationOnScreen(pullLoc)
                hsv.getLocationOnScreen(hsvLoc)
                tableCenterY = (hsvLoc[1] - pullLoc[1]) + hsv.height * 0.5f
            }
            dispatchDrag(instrumentation, pullLayout, w * 0.78f, tableCenterY, w * 0.22f, tableCenterY)
            SystemClock.sleep(250L)
            val tableAfter = captureSnap()
            var scrolledX = 0
            onMain(instrumentation) {
                scrolledX = tableScrollRef?.scrollX ?: 0
                val listView = reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                tableScrollRef?.let { listView?.removeHeaderView(it) }
                reader.stopPlaybackForTest()
            }
            logSnapshot("SCROLLABLE_TABLE_FIGURE", tableBefore, tableAfter)
            check(scrolledX > 0) { "Horizontal drag over scrollable table/figure did not scroll child (scrollX=$scrolledX)" }
            check(tableAfter.chapterIndex == tableBefore.chapterIndex &&
                tableAfter.narrationGeneration == tableBefore.narrationGeneration &&
                tableAfter.chapterCommitCount == tableBefore.chapterCommitCount) {
                "Horizontal drag over scrollable table/figure hijacked chapter swipe or disturbed TTS"
            }

            // Inline note coexistence: tap the noteref link in Ch 1 and verify inline footnote dialog opens cleanly
            onMain(instrumentation) {
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                listView.setSelection(0)
            }
            SystemClock.sleep(150L)
            val noteBefore = captureSnap()
            onMain(instrumentation) {
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                var tapped = false
                for (i in 0 until listView.childCount) {
                    val tv = listView.getChildAt(i) as? TextView ?: continue
                    val idx = tv.text.toString().indexOf("[1]")
                    if (idx >= 0 && tv.layout != null) {
                        val line = tv.layout.getLineForOffset(idx)
                        val x = tv.totalPaddingLeft + tv.layout.getPrimaryHorizontal(idx + 1)
                        val y = tv.totalPaddingTop + (tv.layout.getLineTop(line) + tv.layout.getLineBottom(line)) * 0.5f
                        val now = SystemClock.uptimeMillis()
                        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                        val up = MotionEvent.obtain(now, now + 20L, MotionEvent.ACTION_UP, x, y, 0)
                        tv.dispatchTouchEvent(down)
                        tv.dispatchTouchEvent(up)
                        down.recycle()
                        up.recycle()
                        tapped = true
                        break
                    }
                }
                check(tapped) { "Could not locate inline footnote link [1] in Ch 1" }
            }
            waitUntil(timeoutMs = 5_000L) {
                var showing = false
                onMain(instrumentation) { showing = reader.activeInlineNoteDialog?.isShowing == true }
                showing
            }
            onMain(instrumentation) { reader.activeInlineNoteDialog?.dismiss() }
            val noteAfter = captureSnap()
            check(noteAfter.chapterIndex == noteBefore.chapterIndex && noteAfter.savedChapterIndex == noteBefore.savedChapterIndex) {
                "Inline note tap unexpectedly altered chapter or saved locator"
            }

            // Vertical chapter pull coexistence: at top of Ch 1, vertical pull DOWN navigates to Ch 0
            onMain(instrumentation) {
                val listView = checkNotNull(reader.window.decorView.findViewWithTag<ListView>("reader_blocks_list"))
                listView.setSelectionFromTop(0, 0)
            }
            SystemClock.sleep(150L)
            val pullBefore = captureSnap()
            dispatchDrag(instrumentation, pullLayout, w * 0.50f, h * 0.20f, w * 0.50f, h * 0.85f, steps = 16, stepDurationMs = 16L)
            waitUntil(timeoutMs = 8_000L, diag = { captureSnap().toString() }) {
                captureSnap().chapterIndex == 0
            }
            val pullAfter = captureSnap()
            logSnapshot("VERTICAL_PULL_PREV", pullBefore, pullAfter)
            check(pullAfter.chapterCommitCount == pullBefore.chapterCommitCount + 1) {
                "Vertical chapter pull expected exactly 1 commit"
            }

            // Finish LTR reader before RTL verification
            onMain(instrumentation) {
                reader.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                reader.finish()
            }
            readerActivity = null
            SystemClock.sleep(200L)

            // RTL order verification: open 2-chapter RTL EPUB; left-to-right (dx > 0) = NEXT, right-to-left (dx < 0) = PREVIOUS
            val rtlOpf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:b03-rtl-fixture</dc:identifier>
                    <dc:title>B03 RTL Fixture</dc:title>
                    <dc:creator>Holos Test</dc:creator>
                    <dc:language>ar</dc:language>
                  </metadata>
                  <manifest>
                    <item id="rch0" href="text/rch0.xhtml" media-type="application/xhtml+xml"/>
                    <item id="rch1" href="text/rch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine page-progression-direction="rtl">
                    <itemref idref="rch0"/>
                    <itemref idref="rch1"/>
                  </spine>
                </package>
            """.trimIndent()
            fun rtlHtml(title: String): String = """
                <html xmlns="http://www.w3.org/1999/xhtml" dir="rtl" xml:lang="ar">
                <body dir="rtl">
                  <h1 dir="rtl">$title</h1>
                  <p dir="rtl">هذا نص عربي لاختبار اتجاه التمرير من اليمين إلى اليسار في قارئ الكتب الإلكترونية.</p>
                  <p dir="rtl">فقرة ثانية للتأكد من اكتشاف اتجاه النص من اليمين إلى اليسار بشكل صحيح.</p>
                </body></html>
            """.trimIndent()

            writeSyntheticEpubBytes(
                rtlEpub,
                mapOf(
                    "META-INF/container.xml" to container.toByteArray(Charsets.UTF_8),
                    "EPUB/content.opf" to rtlOpf.toByteArray(Charsets.UTF_8),
                    "EPUB/text/rch0.xhtml" to rtlHtml("الفصل الأول RTL_ONE").toByteArray(Charsets.UTF_8),
                    "EPUB/text/rch1.xhtml" to rtlHtml("الفصل الثاني RTL_TWO").toByteArray(Charsets.UTF_8),
                ),
            )
            rtlBook = db.importFromUri(android.net.Uri.fromFile(rtlEpub), rtlEpub.name)
            val rtlRec = checkNotNull(rtlBook)
            val rtlIntent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, rtlRec.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            rtlActivity = instrumentation.startActivitySync(rtlIntent) as ReaderActivity
            val rtlReader = checkNotNull(rtlActivity)

            waitUntil(diag = { visibleFirstBlockText(rtlReader) }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(rtlReader).contains("RTL_ONE")
                }
                ok
            }
            var rtlPull: ChapterPullLayout? = null
            var rtlW = 0
            var rtlH = 0
            onMain(instrumentation) {
                check(rtlReader.isRtlForTest()) { "RTL book was not detected as RTL by ReaderActivity" }
                val pull = checkNotNull(rtlReader.window.decorView.findViewWithTag<ChapterPullLayout>("reader_chapter_pull_layout"))
                rtlPull = pull
                rtlW = pull.width
                rtlH = pull.height
            }
            val rtlLayout = checkNotNull(rtlPull)
            val rtlMidY = rtlH * 0.50f
            // In RTL, left-to-right (dx > 0) advances to NEXT chapter (Ch 0 -> Ch 1)
            dispatchDrag(instrumentation, rtlLayout, rtlW * 0.22f, rtlMidY, rtlW * 0.78f, rtlMidY)
            waitUntil(diag = { visibleFirstBlockText(rtlReader) }) {
                var ok = false
                onMain(instrumentation) { ok = visibleFirstBlockText(rtlReader).contains("RTL_TWO") }
                ok
            }
            // In RTL, right-to-left (dx < 0) returns to PREVIOUS chapter (Ch 1 -> Ch 0)
            dispatchDrag(instrumentation, rtlLayout, rtlW * 0.78f, rtlMidY, rtlW * 0.22f, rtlMidY)
            waitUntil(diag = { visibleFirstBlockText(rtlReader) }) {
                var ok = false
                onMain(instrumentation) { ok = visibleFirstBlockText(rtlReader).contains("RTL_ONE") }
                ok
            }
            Log.i("B03_TELEMETRY", "RTL_ORDER | PASS (L->R advanced Ch0->Ch1, R->L returned Ch1->Ch0)")
        } finally {
            readerActivity?.let { act ->
                onMain(instrumentation) {
                    act.stopPlaybackForTest()
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    act.finish()
                }
            }
            rtlActivity?.let { act ->
                onMain(instrumentation) {
                    act.stopPlaybackForTest()
                    act.finish()
                }
            }
            seededWavs.forEach { runCatching { deleteOfflineCacheFiles(it) } }
            ltrBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            rtlBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            ltrEpub.delete()
            rtlEpub.delete()
            prefs.chapterSwipeEnabled = origSwipe
            prefs.fullscreenStatusOverlayEnabled = origOverlay
            prefs.fullscreenMode = origFullscreen
            prefs.showFooter = origShowFooter
            prefs.footerTapHidden = origFooterHidden
            prefs.reduceMotionEnabled = origReduceMotion
            prefs.screenOrientation = origOrientation
        }
        }
}
