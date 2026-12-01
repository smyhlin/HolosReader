package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.EpubSession
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ReaderFontsThemeGalleryInstrumentedTests {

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

    private fun waitUntil(timeoutMs: Long = 10_000L, diag: (() -> String)? = null, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(60L)
        }
        val extra = diag?.let { " | state=${runCatching(it).getOrElse { e -> e.message }}" }.orEmpty()
        error("Timed out after ${timeoutMs}ms waiting for Reader UI condition$extra")
    }

    private fun pngBytes(color: Int, width: Int = 64, height: Int = 64): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun writeSyntheticBinaryEpub(file: File, entries: Map<String, ByteArray>) {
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

    fun verifiesPackagedFontsLicensesAndBoldFallback(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val assets = target.assets

        val packagedFonts = assets.list("fonts")?.toSet().orEmpty()
        val expectedFonts = listOf(
            "DejaVuSerif.ttf",
            "DejaVuSerif-Bold.ttf",
            "LiberationSerif-Regular.ttf",
            "LiberationSerif-Bold.ttf",
            "OpenSans-Regular.ttf",
            "OpenSans-Bold.ttf",
        )
        for (font in expectedFonts) {
            check(font in packagedFonts) { "Missing packaged font asset: fonts/$font (found=$packagedFonts)" }
        }

        val packagedLicenses = assets.list("licenses")?.toSet().orEmpty()
        val expectedLicenses = mapOf(
            "dejavu-fonts-LICENSE.txt" to "Bitstream Vera Fonts Copyright",
            "liberation-serif-OFL.txt" to "SIL OPEN FONT LICENSE",
            "open-sans-OFL.txt" to "SIL OPEN FONT LICENSE",
        )
        for ((licName, marker) in expectedLicenses) {
            check(licName in packagedLicenses) {
                "Missing packaged license asset: licenses/$licName (found=$packagedLicenses)"
            }
            val content = assets.open("licenses/$licName").bufferedReader().use { it.readText() }
            check(content.contains(marker)) { "License asset licenses/$licName missing expected marker '$marker'" }
        }

        val options = ReaderFontCatalog.availableOptions(packagedFonts)
        val keys = options.map { it.key }
        check(keys == listOf("DEJAVU_SERIF", "LIBERATION_SERIF", "OPEN_SANS", "SANS", "SERIF", "MONO")) {
            "Unexpected shipped font catalog keys: $keys"
        }
        val regularFaces = keys.associateWith { ReaderSettingsActivity.resolveFontAsset(target, it, bold = false) }
        val boldFaces = keys.associateWith { ReaderSettingsActivity.resolveFontAsset(target, it, bold = true) }
        for (k in keys) {
            check(regularFaces[k] != null) { "Regular typeface null for $k" }
            check(boldFaces[k] != null) { "Bold typeface null for $k" }
        }
        check(regularFaces["OPEN_SANS"] !== regularFaces["DEJAVU_SERIF"])
        check(regularFaces["OPEN_SANS"] !== regularFaces["LIBERATION_SERIF"])
        check(regularFaces["OPEN_SANS"] !== regularFaces["SANS"])

        // Bold fallback with missing-bold fixture (catalog resolver)
        var synthesizedFromRegular = false
        val openSansRegular = Typeface.createFromAsset(assets, "fonts/OpenSans-Regular.ttf")
        val missingBoldResolved = ReaderFontCatalog.resolveFace(
            familyKey = "OPEN_SANS",
            bold = true,
            loadAsset = { path -> if (path.contains("Bold")) null else openSansRegular },
            synthesizeBold = { regular ->
                synthesizedFromRegular = (regular === openSansRegular)
                Typeface.create(regular, Typeface.BOLD)
            },
            platformFace = { _, _ -> Typeface.SANS_SERIF },
        )
        check(synthesizedFromRegular) { "Expected bold fallback to synthesize bold from regular asset when bold asset is missing" }
        check(missingBoldResolved.isBold) { "Synthesized bold typeface should report isBold=true" }

        // Bold fallback with missing-bold fixture in an actual EPUB (regular-only embedded TTF)
        val regularOnlyEpub = File(target.cacheDir, "a03_missing_bold_fixture.epub")
        try {
            val openSansBytes = assets.open("fonts/OpenSans-Regular.ttf").use { it.readBytes() }
            writeSyntheticBinaryEpub(
                regularOnlyEpub,
                mapOf(
                    "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/package.opf" to """<?xml version="1.0" encoding="UTF-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Missing Bold Fixture</dc:title><dc:language>uk</dc:language></metadata><manifest><item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/><item id="freg" href="fonts/CustomRegular.ttf" media-type="font/ttf"/></manifest><spine><itemref idref="ch1"/></spine></package>""".toByteArray(),
                    "OEBPS/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Ґґ Єє Іі Її</p></body></html>""".toByteArray(),
                    "OEBPS/fonts/CustomRegular.ttf" to openSansBytes,
                ),
            )
            EpubSession(regularOnlyEpub).use { session ->
                val regTf = checkNotNull(session.resolveBookTypeface(target.cacheDir, bold = false))
                val boldTf = checkNotNull(session.resolveBookTypeface(target.cacheDir, bold = true))
                check(boldTf.isBold) { "Synthesized EPUB bold fallback did not set isBold=true" }
                check(boldTf !== regTf) { "Synthesized EPUB bold fallback should differ from regular typeface" }
            }
        } finally {
            regularOnlyEpub.delete()
        }
    }

    fun verifiesActualEmbeddedEpubFontPrecedenceAndGalleryNavigation(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val origFont = prefs.fontFamily
        val origOverride = prefs.overrideBookFont
        val origWeight = prefs.fontWeight

        val epubFile = File(target.cacheDir, "a03_embedded_font_gallery_${System.currentTimeMillis()}.epub")
        val db = BookDatabase(target)
        var bookId: String? = null
        var activity: ReaderActivity? = null

        try {
            val embeddedFontBytes = target.assets.open("fonts/DejaVuSerif.ttf").use { it.readBytes() }
            val img1Bytes = pngBytes(Color.rgb(180, 40, 40))
            val img2Bytes = pngBytes(Color.rgb(40, 80, 190))

            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>A03 Font And Gallery Fixture</dc:title>
                    <dc:creator>Atomic II</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="css" href="style.css" media-type="text/css"/>
                    <item id="font1" href="fonts/BookSerif.ttf" media-type="font/ttf"/>
                    <item id="img1" href="images/fig1.png" media-type="image/png"/>
                    <item id="img2" href="images/fig2.png" media-type="image/png"/>
                  </manifest>
                  <spine><itemref idref="ch1"/></spine>
                </package>
            """.trimIndent()

            val css = """
                @font-face { font-family: "BookSerif"; src: url("fonts/BookSerif.ttf"); }
                body { font-family: "BookSerif", serif; }
            """.trimIndent()

            val ch1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <head><link rel="stylesheet" type="text/css" href="style.css"/></head>
                  <body>
                    <h1>Розділ перший: Ґґ Єє Іі Її</h1>
                    <p>Перший абзац тексту з українськими літерами Ґґ Єє Іі Її для перевірки шрифту.</p>
                    <figure>
                      <img src="images/fig1.png" alt="First diagram alt"/>
                      <figcaption>Caption one</figcaption>
                    </figure>
                    <p>Середній абзац між двома ілюстраціями.</p>
                    <figure>
                      <img src="images/fig2.png" alt="Second diagram alt"/>
                      <figcaption>Caption two</figcaption>
                    </figure>
                    <p>Заключний абзац розділу.</p>
                  </body>
                </html>
            """.trimIndent()

            writeSyntheticBinaryEpub(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/package.opf" to opf.toByteArray(),
                    "OEBPS/style.css" to css.toByteArray(),
                    "OEBPS/ch1.xhtml" to ch1.toByteArray(),
                    "OEBPS/fonts/BookSerif.ttf" to embeddedFontBytes,
                    "OEBPS/images/fig1.png" to img1Bytes,
                    "OEBPS/images/fig2.png" to img2Bytes,
                ),
            )

            val record = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import synthetic EPUB fixture"
            }
            bookId = record.id

            prefs.fontFamily = "OPEN_SANS"
            prefs.fontWeight = 400
            prefs.overrideBookFont = false

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            fun findBodyTextViewOnMain(): TextView? {
                val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().firstOrNull() ?: return null
                return descendants(lv)
                    .filterIsInstance<TextView>()
                    .firstOrNull { it.text?.toString()?.contains("Перший абзац тексту") == true }
            }

            waitUntil(10_000L, diag = { "waiting for Reader chapter text" }) {
                var ok = false
                onMain(instrumentation) { ok = findBodyTextViewOnMain() != null }
                ok
            }
            val openSansTf = ReaderSettingsActivity.resolveFontAsset(reader, "OPEN_SANS", bold = false)

            // 1. overrideBookFont = false -> uses embedded BookSerif.ttf, NOT OPEN_SANS
            var tfOff: Typeface? = null
            onMain(instrumentation) { tfOff = findBodyTextViewOnMain()?.typeface }
            check(tfOff != null && tfOff !== openSansTf) {
                "Expected embedded EPUB font precedence when overrideBookFont=false, but got OPEN_SANS or null"
            }

            // 2. overrideBookFont = true -> switches to OPEN_SANS
            prefs.overrideBookFont = true
            onMain(instrumentation) {
                val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().first()
                (lv.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
            }
            instrumentation.waitForIdleSync()
            waitUntil(5_000L, diag = { "waiting for overrideBookFont=true typeface switch" }) {
                var switched = false
                onMain(instrumentation) { switched = (findBodyTextViewOnMain()?.typeface === openSansTf) }
                switched
            }

            // 3. Gallery Previous/Next + focus/scroll return with 2 illustrations
            prefs.overrideBookFont = false
            var initialFirstVisible = -1
            var clickedImage = false
            waitUntil(8_000L, diag = { "waiting for first illustration ImageView" }) {
                onMain(instrumentation) {
                    val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val imgView = descendants(lv).filterIsInstance<ImageView>().firstOrNull {
                            it.contentDescription?.toString()?.contains("First diagram alt") == true
                        }
                        if (imgView != null) {
                            initialFirstVisible = lv.firstVisiblePosition
                            imgView.performClick()
                            clickedImage = true
                        }
                    }
                }
                clickedImage
            }

            fun findDialogRoot(): View? {
                val wmClass = Class.forName("android.view.WindowManagerGlobal")
                val wm = wmClass.getMethod("getInstance").invoke(null)
                val viewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val views = viewsField.get(wm) as List<View>
                return views.lastOrNull { root ->
                    descendants(root).filterIsInstance<TextView>().any {
                        val t = it.text?.toString().orEmpty()
                        t == "1 / 2" || t == "2 / 2"
                    }
                }
            }

            waitUntil(8_000L, diag = { "waiting for gallery dialog 1 / 2" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "1 / 2" }
                }
                ready
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                val iv = descendants(dlg).filterIsInstance<ImageView>().first { !it.contentDescription.isNullOrBlank() }
                val prev = tvs.first { it.text.toString().contains("←") }
                val next = tvs.first { it.text.toString().contains("→") }
                check(!prev.isEnabled) { "Expected Previous disabled on 1 / 2" }
                check(next.isEnabled) { "Expected Next enabled on 1 / 2" }
                check(iv.contentDescription.toString().contains("First diagram alt")) {
                    "Unexpected image contentDescription on item 1: ${iv.contentDescription}"
                }
                next.performClick()
            }

            waitUntil(5_000L, diag = { "waiting for gallery dialog 2 / 2" }) {
                var atSecond = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    atSecond = descendants(dlg).filterIsInstance<TextView>().any { it.text.toString() == "2 / 2" }
                }
                atSecond
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                val iv = descendants(dlg).filterIsInstance<ImageView>().first { !it.contentDescription.isNullOrBlank() }
                val prev = tvs.first { it.text.toString().contains("←") }
                val next = tvs.first { it.text.toString().contains("→") }
                check(prev.isEnabled) { "Expected Previous enabled on 2 / 2" }
                check(!next.isEnabled) { "Expected Next disabled on 2 / 2" }
                check(iv.contentDescription.toString().contains("Second diagram alt")) {
                    "Unexpected image contentDescription on item 2: ${iv.contentDescription}"
                }
                check(tvs.any { it.text.toString() == "Caption two" }) { "Expected Caption two on item 2" }
                prev.performClick()
            }

            waitUntil(5_000L, diag = { "waiting for gallery dialog back to 1 / 2" }) {
                var atFirst = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    atFirst = descendants(dlg).filterIsInstance<TextView>().any { it.text.toString() == "1 / 2" }
                }
                atFirst
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val closeBtn = descendants(dlg).filterIsInstance<TextView>().first {
                    val t = it.text?.toString().orEmpty()
                    t.equals("Close", ignoreCase = true) || t.equals("Закрити", ignoreCase = true)
                }
                closeBtn.performClick()
            }

            waitUntil(5_000L, diag = { "waiting for gallery dialog dismiss" }) {
                var dismissed = false
                onMain(instrumentation) { dismissed = (findDialogRoot() == null) }
                dismissed
            }

            onMain(instrumentation) {
                val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().first()
                check(lv.firstVisiblePosition == initialFirstVisible) {
                    "Expected scroll position $initialFirstVisible after gallery dismiss, got ${lv.firstVisiblePosition}"
                }
            }
        } finally {
            prefs.fontFamily = origFont
            prefs.overrideBookFont = origOverride
            prefs.fontWeight = origWeight
            onMain(instrumentation) { activity?.finish() }
            bookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            epubFile.delete()
        }
    }

    fun verifiesIndependentReaderThemeModeAndReset(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val origLibraryTheme = prefs.theme
        val origFollows = prefs.readerThemeFollowsLibrary
        val origOverride = prefs.readerThemeOverride

        var activity: ReaderSettingsActivity? = null
        try {
            prefs.theme = ReaderTheme.LIGHT
            prefs.resetReaderThemeToLibrary()

            val intent = Intent(target, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_AS_SHEET, true)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 2)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val settings = checkNotNull(activity)
            instrumentation.waitForIdleSync()

            onMain(instrumentation) {
                val closeBtn = descendants(settings.window.decorView).firstOrNull {
                    val desc = it.contentDescription?.toString().orEmpty()
                    desc.equals("Close", ignoreCase = true) || desc.equals("Закрити", ignoreCase = true)
                }
                checkNotNull(closeBtn) { "Expected labeled Close back button in ReaderSettingsActivity" }
                val minPx = (48f * settings.resources.displayMetrics.density).toInt()
                check(closeBtn.width >= minPx - 1 && closeBtn.height >= minPx - 1) {
                    "Back button too small: ${closeBtn.width}x${closeBtn.height}px < ${minPx}px"
                }
            }

            onMain(instrumentation) {
                val followLabel = descendants(settings.window.decorView).filterIsInstance<TextView>().firstOrNull {
                    val txt = it.text?.toString().orEmpty()
                    txt.equals("Reader follows library theme", ignoreCase = true) ||
                        txt.equals("Тема читача як у бібліотеці", ignoreCase = true)
                }
                checkNotNull(followLabel) { "Expected 'Reader follows library theme' toggle row in Theme tab" }
                var clickable: View? = followLabel
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent as? View
                }
                checkNotNull(clickable) { "Follow library theme toggle row had no clickable ancestor" }
                clickable.performClick()
            }
            instrumentation.waitForIdleSync()
            check(!prefs.readerThemeFollowsLibrary) { "Expected readerThemeFollowsLibrary=false after toggling OFF" }

            onMain(instrumentation) {
                val darkLabel = AppStrings.themeLabel(settings, ReaderTheme.DARK)
                val darkTile = descendants(settings.window.decorView).firstOrNull {
                    it.contentDescription?.toString() == darkLabel
                }
                checkNotNull(darkTile) { "Expected theme tile for $darkLabel" }
                darkTile.performClick()
            }
            instrumentation.waitForIdleSync()
            check(!prefs.readerThemeFollowsLibrary) { "Expected readerThemeFollowsLibrary to remain false" }
            check(prefs.effectiveReaderTheme == ReaderTheme.DARK) {
                "Expected effectiveReaderTheme=DARK, got ${prefs.effectiveReaderTheme}"
            }
            check(prefs.theme == ReaderTheme.LIGHT) {
                "Library prefs.theme was mutated! Expected LIGHT, got ${prefs.theme}"
            }

            onMain(instrumentation) {
                val resetRow = descendants(settings.window.decorView).filterIsInstance<TextView>().firstOrNull {
                    val t = it.text?.toString().orEmpty()
                    t.equals("Reset Reader theme", ignoreCase = true) || t.equals("Скинути тему читача", ignoreCase = true)
                }
                checkNotNull(resetRow) { "Expected 'Reset Reader theme' action row" }
                var clickable: View? = resetRow
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent as? View
                }
                checkNotNull(clickable) { "Reset Reader theme row had no clickable ancestor" }
                clickable.performClick()
            }
            instrumentation.waitForIdleSync()
            check(prefs.readerThemeFollowsLibrary) { "Expected readerThemeFollowsLibrary=true after Reset" }
            check(prefs.effectiveReaderTheme == ReaderTheme.LIGHT) {
                "Expected effectiveReaderTheme=LIGHT after Reset, got ${prefs.effectiveReaderTheme}"
            }
            check(prefs.theme == ReaderTheme.LIGHT) { "Library prefs.theme should remain LIGHT" }
        } finally {
            prefs.theme = origLibraryTheme
            if (origFollows) {
                prefs.resetReaderThemeToLibrary()
            } else {
                prefs.readerThemeOverride = origOverride
            }
            onMain(instrumentation) { activity?.finish() }
        }
    }
}
