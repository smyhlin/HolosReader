package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderOrigin
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.VoiceRole
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD UI parity verification for local vs server mode (HolosReader #142, HolosReaderServer #19):
 * - Verifies full-catalog server discovery (>128 KiB mixed Holos + Supertonic + FlashSR catalog)
 * - Verifies server mode hides local CPU/model-download/acceleration controls in ReaderSettingsActivity
 * - Verifies "Check Server Models" fetches and displays the remote model & voice catalog
 * - Verifies normal voice picker in ReaderActivity exposes both Holos and Supertonic model tabs,
 *   supports Holos narrator + Supertonic system AND Supertonic narrator + Holos system,
 *   and keeps Dynamic Emotions strictly opt-in / fail-closed
 * - Verifies switching back to local mode cleanly restores local settings and local voice picker
 */
object VoiceParityServerModeInstrumentedTest {
    private const val TAG = "HolosG09Parity"

    fun verify(instrumentation: Instrumentation, endpointUrl: String, explicitToken: String?) {
        val context = instrumentation.targetContext
        val prefs = ReaderPreferences(context)
        val settings = ReaderServerSettings(context)
        val savedServerPrefs = com.holos.reader.test.SharedPrefsSnapshot.capture(context, "reader_server")

        val savedCpuThreads = prefs.cpuThreads
        val savedAccel = prefs.onnxAccelerator
        val savedAdaptive = prefs.adaptiveVoicesEnabled
        val savedLang = prefs.appLanguage

        val epubFile = File(context.cacheDir, "g09_parity_${UUID.randomUUID()}.epub")
        var importedBook: BookRecord? = null
        val db = BookDatabase(context)

        fun onMain(block: () -> Unit) {
            var err: Throwable? = null
            instrumentation.runOnMainSync { err = runCatching(block).exceptionOrNull() }
            err?.let { throw it }
        }

        fun collectTexts(root: View): List<String> {
            val out = mutableListOf<String>()
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE) return
                if (v is TextView && !v.text.isNullOrBlank()) out += v.text.toString()
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(root)
            return out
        }

        fun findTextView(root: View, predicate: (String) -> Boolean): TextView? {
            fun walk(v: View): TextView? {
                if (v.visibility != View.VISIBLE) return null
                if (v is TextView && predicate(v.text?.toString().orEmpty())) return v
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))?.let { return it }
                }
                return null
            }
            return walk(root)
        }

        fun findClickableAncestor(v: View): View {
            var cur: View? = v
            while (cur != null) {
                if (cur.isClickable) return cur
                cur = cur.parent as? View
            }
            return v
        }

        fun activeWindowTexts(): List<String> {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return emptyList()
            val out = mutableListOf<String>()
            fun walk(n: AccessibilityNodeInfo) {
                n.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
                for (i in 0 until n.childCount) n.getChild(i)?.let(::walk)
            }
            walk(root)
            return out
        }

        try {
            // Force English UI and clean local baseline
            prefs.appLanguage = "en"
            settings.remove()
            prefs.cpuThreads = 3
            prefs.onnxAccelerator = HolosEngineHolder.EP_XNNPACK
            prefs.adaptiveVoicesEnabled = false

            // 1. LOCAL MODE: verify local controls are visible in ReaderSettingsActivity
            val localSettingsAct = instrumentation.startActivitySync(
                Intent(context, ReaderSettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4),
            ) as ReaderSettingsActivity
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)
            var localTexts = emptyList<String>()
            onMain { localTexts = collectTexts(localSettingsAct.window.decorView) }
            check(localTexts.any { "Voice & ONNX Engine" in it }) { "Local mode missing Voice & ONNX Engine: $localTexts" }
            check(localTexts.any { "Speech acceleration" in it }) { "Local mode missing Speech acceleration" }
            check(localTexts.any { "CPU Threads (ONNX)" in it }) { "Local mode missing CPU Threads (ONNX)" }
            check(localTexts.any { "Verify" in it }) { "Local mode missing local model integrity/download controls" }
            check(localTexts.none { "Check Server Models" in it }) { "Local mode should not show Check Server Models" }
            Log.i(TAG, "PASS_LOCAL_SETTINGS controls_visible=true")
            onMain { localSettingsAct.finish() }
            instrumentation.waitForIdleSync()

            // 2. SERVER MODE: discover full 37-voice catalog (>128 KiB) and enable narration
            val origin = ReaderOrigin.parse(endpointUrl)
            val token = explicitToken?.trim()?.ifEmpty { null }
            val api = ReaderApiV1(origin, token, context)
            val caps = api.discover()
            val mixedChoices = checkNotNull(caps.mixedVoices?.choices()) { "Expected mixedVoices catalog" }
            val holosCount = mixedChoices.voices.count { it.id.startsWith("holos-") }
            val superCount = mixedChoices.voices.count { it.id.startsWith("supertonic-") }
            check(holosCount >= 27 && superCount >= 10) {
                "Expected full Holos+Supertonic catalog, got holos=$holosCount supertonic=$superCount"
            }
            Log.i(TAG, "PASS_DISCOVER holos=$holosCount supertonic=$superCount total=${mixedChoices.voices.size}")

            val ep = ReaderServerSettings.Endpoint(origin, token)
            check(settings.saveTested(ep, caps, null))
            check(settings.enableNarration(ep))
            check(settings.emotionFor(ep) == null && !settings.emotionWasRequested(ep))

            // 3. SERVER MODE in ReaderSettingsActivity: local controls hidden, Check Server Models returns remote catalog
            val serverSettingsAct = instrumentation.startActivitySync(
                Intent(context, ReaderSettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4),
            ) as ReaderSettingsActivity
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)
            var serverTexts = emptyList<String>()
            onMain { serverTexts = collectTexts(serverSettingsAct.window.decorView) }
            check(serverTexts.any { "Server Narration" in it }) { "Server mode missing Server Narration header" }
            check(serverTexts.none { "Speech acceleration" in it }) { "Server mode must hide Speech acceleration" }
            check(serverTexts.none { "CPU Threads (ONNX)" in it }) { "Server mode must hide CPU Threads (ONNX)" }
            check(serverTexts.none { "Verify SHA-256" in it }) { "Server mode must hide local model integrity/download controls" }
            check(serverTexts.any { "Check Server Models" in it }) { "Server mode missing Check Server Models row" }
            check(serverTexts.any { "Dynamic Emotions" in it }) { "Server mode missing Dynamic Emotions row" }
            Log.i(TAG, "PASS_SERVER_SETTINGS local_controls_hidden=true")

            // Click "Check Server Models" and verify remote catalog dialog content
            onMain {
                val tv = checkNotNull(findTextView(serverSettingsAct.window.decorView) { "Check Server Models" in it })
                findClickableAncestor(tv).performClick()
            }
            var dialogText = ""
            val deadline = SystemClock.uptimeMillis() + 15_000L
            while (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(250)
                val joined = activeWindowTexts().joinToString("\n")
                if ("Server Models" in joined && "Fetching" !in joined &&
                    ("holos-uk" in joined.lowercase() || "holostts" in joined.lowercase() || "supertonic" in joined.lowercase())
                ) {
                    dialogText = joined
                    break
                }
            }
            check(dialogText.isNotEmpty()) { "Check Server Models did not populate remote catalog: ${activeWindowTexts()}" }
            check("supertonic" in dialogText.lowercase() && ("holos" in dialogText.lowercase())) {
                "Remote catalog missing Holos/Supertonic entries: $dialogText"
            }
            Log.i(TAG, "PASS_CHECK_MODELS summary=${dialogText.replace('\n', ' ').take(220)}")
            onMain { serverSettingsAct.finish() }
            instrumentation.waitForIdleSync()

            // 4. NORMAL VOICE PICKER in ReaderActivity (Server Mode): Holos narrator + Supertonic system AND reverse
            writeSyntheticEpub(epubFile)
            val book = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import synthetic EPUB fixture"
            }
            importedBook = book
            val readerAct = instrumentation.startActivitySync(
                Intent(context, ReaderActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id),
            ) as ReaderActivity
            instrumentation.waitForIdleSync()
            SystemClock.sleep(800)

            val sheetField = ReaderActivity::class.java.getDeclaredField("audioSheet").apply { isAccessible = true }
            val sheet = sheetField.get(readerAct) as AudioSheetController

            fun fieldView(name: String): View {
                val f = AudioSheetController::class.java.getDeclaredField(name).apply { isAccessible = true }
                return f.get(sheet) as View
            }

            onMain {
                sheet.showVoiceSettings("G09 Synthetic Parity", "Chapter 1", null, 0, false, false)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)

            // Verify both Holos and Supertonic model tabs are shown in normal voice picker
            var modelTabs = emptyList<String>()
            onMain {
                val modelRow = fieldView("voiceModelRow") as LinearLayout
                check(modelRow.visibility == View.VISIBLE && modelRow.childCount >= 2) {
                    "Expected >=2 model tabs in server voice picker, got vis=${modelRow.visibility} count=${modelRow.childCount}"
                }
                modelTabs = (0 until modelRow.childCount).map { (modelRow.getChildAt(it) as TextView).text.toString() }
            }
            check(modelTabs.any { "Holos" in it } && modelTabs.any { "Supertonic" in it }) {
                "Expected Holos & Supertonic tabs, got $modelTabs"
            }

            // Enable Adaptive Voices (3 Roles) via normal toggle pill
            onMain {
                val pill = fieldView("adaptiveTogglePill") as TextView
                if (pill.text.toString().equals("Off", ignoreCase = true)) findClickableAncestor(pill).performClick()
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)

            fun selectRoleAndModelAndPickFirstVoice(role: VoiceRole, modelSubstring: String) {
                onMain {
                    @Suppress("UNCHECKED_CAST")
                    val rolePillsField = AudioSheetController::class.java.getDeclaredField("rolePills").apply { isAccessible = true }
                    val rolePills = rolePillsField.get(sheet) as Map<VoiceRole, Triple<LinearLayout, TextView, TextView>>
                    checkNotNull(rolePills[role]).first.performClick()

                    val modelRow = fieldView("voiceModelRow") as LinearLayout
                    val tab = (0 until modelRow.childCount)
                        .map { modelRow.getChildAt(it) as TextView }
                        .first { modelSubstring in it.text.toString() }
                    tab.performClick()

                    val listContainer = fieldView("voiceListContainer") as LinearLayout
                    val row = (0 until listContainer.childCount)
                        .map { listContainer.getChildAt(it) }
                        .first { v -> v is ViewGroup && v.isClickable }
                    row.performClick()
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(200)
            }

            // Assignment A: Holos narrator + Supertonic system
            selectRoleAndModelAndPickFirstVoice(VoiceRole.NARRATOR, "Holos")
            selectRoleAndModelAndPickFirstVoice(VoiceRole.SYSTEM, "Supertonic")
            val planForward = checkNotNull(settings.remoteVoicePlan(ep)) { "Expected persisted forward remoteVoicePlan" }
            check(planForward.voiceIds[VoiceRole.NARRATOR.ordinal].startsWith("holos-")) {
                "Expected Holos narrator, got ${planForward.voiceIds}"
            }
            check(planForward.voiceIds[VoiceRole.SYSTEM.ordinal].startsWith("supertonic-")) {
                "Expected Supertonic system, got ${planForward.voiceIds}"
            }
            Log.i(TAG, "PASS_VOICE_PICKER_FORWARD plan=${planForward.voiceIds}")

            // Assignment B (Reverse): Supertonic narrator + Holos system
            selectRoleAndModelAndPickFirstVoice(VoiceRole.NARRATOR, "Supertonic")
            selectRoleAndModelAndPickFirstVoice(VoiceRole.SYSTEM, "Holos")
            val planReversed = checkNotNull(settings.remoteVoicePlan(ep)) { "Expected persisted reversed remoteVoicePlan" }
            check(planReversed.voiceIds[VoiceRole.NARRATOR.ordinal].startsWith("supertonic-")) {
                "Expected Supertonic narrator, got ${planReversed.voiceIds}"
            }
            check(planReversed.voiceIds[VoiceRole.SYSTEM.ordinal].startsWith("holos-")) {
                "Expected Holos system, got ${planReversed.voiceIds}"
            }
            Log.i(TAG, "PASS_VOICE_PICKER_REVERSED plan=${planReversed.voiceIds}")

            // 5. SWITCH BACK TO LOCAL MODE: verify local settings & local voice picker restore cleanly
            settings.disableNarration()
            check(settings.forNarration() == null)

            onMain {
                sheet.hide()
                sheet.showVoiceSettings("G09 Synthetic Parity", "Chapter 1", null, 0, false, false)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(200)
            onMain {
                val pill = fieldView("adaptiveTogglePill") as TextView
                check(pill.text.toString().equals("Off", ignoreCase = true)) {
                    "Expected local adaptiveVoicesEnabled=false restored in voice picker, got ${pill.text}"
                }
                sheet.hide()
                readerAct.finish()
            }
            instrumentation.waitForIdleSync()

            val restoredAct = instrumentation.startActivitySync(
                Intent(context, ReaderSettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 4),
            ) as ReaderSettingsActivity
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)
            var restoredTexts = emptyList<String>()
            onMain { restoredTexts = collectTexts(restoredAct.window.decorView) }
            check(restoredTexts.any { "Voice & ONNX Engine" in it }) { "Restored local mode missing Voice & ONNX Engine" }
            check(restoredTexts.any { "Speech acceleration" in it }) { "Restored local mode missing Speech acceleration" }
            check(restoredTexts.any { "CPU Threads (ONNX)" in it }) { "Restored local mode missing CPU Threads (ONNX)" }
            check(restoredTexts.any { "Verify" in it }) { "Restored local mode missing local model controls" }
            check(restoredTexts.none { "Check Server Models" in it }) { "Restored local mode must hide Check Server Models" }
            check(prefs.cpuThreads == 3 && prefs.onnxAccelerator == HolosEngineHolder.EP_XNNPACK && !prefs.adaptiveVoicesEnabled) {
                "Local prefs were mutated across server mode switch: cpu=${prefs.cpuThreads}, accel=${prefs.onnxAccelerator}, adaptive=${prefs.adaptiveVoicesEnabled}"
            }
            Log.i(TAG, "PASS_RESTORE_LOCAL cpuThreads=${prefs.cpuThreads} accel=${prefs.onnxAccelerator}")
            onMain { restoredAct.finish() }
            instrumentation.waitForIdleSync()
            Log.i(TAG, "PASS_G09_VOICE_PARITY_UI")
        } finally {
            runCatching { savedServerPrefs.restore() }
            runCatching { prefs.cpuThreads = savedCpuThreads }
            runCatching { prefs.onnxAccelerator = savedAccel }
            runCatching { prefs.adaptiveVoicesEnabled = savedAdaptive }
            runCatching { prefs.appLanguage = savedLang }
            importedBook?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            runCatching { epubFile.delete() }
            runCatching { db.close() }
        }
    }

    private fun writeSyntheticEpub(dest: File) {
        val mimetype = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""".toByteArray(Charsets.UTF_8)
        val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="uid" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">g09-synthetic</dc:identifier>
    <dc:title>G09 Synthetic Parity</dc:title>
    <dc:language>uk</dc:language>
  </metadata>
  <manifest>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/></spine>
</package>""".toByteArray(Charsets.UTF_8)
        val xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter 1</title></head><body>
<h1>Chapter 1</h1>
<p>Синтетичний абзац один відкриває коридор на світанку. Тихі кроки лунали вздовж кам'яної стіни.</p>
<p>[СИСТЕМА] Перевірка стану завершена. Рівень заряду становить дев'яносто чотири відсотки.</p>
<p>— Ти перевірив маршрут перед сходом сонця? — запитав провідник.</p>
</body></html>""".toByteArray(Charsets.UTF_8)

        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            val mtEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                compressedSize = mimetype.size.toLong()
                crc = CRC32().apply { update(mimetype) }.value
            }
            zos.putNextEntry(mtEntry)
            zos.write(mimetype)
            zos.closeEntry()
            for ((name, bytes) in listOf(
                "META-INF/container.xml" to containerXml,
                "OEBPS/content.opf" to opf,
                "OEBPS/ch1.xhtml" to xhtml,
            )) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }
}
