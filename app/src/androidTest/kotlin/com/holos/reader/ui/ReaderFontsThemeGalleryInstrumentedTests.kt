package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private data class A11yNodeSnapshot(
        val contentDescription: String,
        val stateDescription: String?,
        val text: String?,
    )

    private fun captureA11yNode(view: View): A11yNodeSnapshot {
        val info = AccessibilityNodeInfo.obtain()
        try {
            view.onInitializeAccessibilityNodeInfo(info)
            val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                info.stateDescription?.toString()
            } else {
                null
            }
            return A11yNodeSnapshot(
                contentDescription = info.contentDescription?.toString().orEmpty(),
                stateDescription = state,
                text = info.text?.toString(),
            )
        } finally {
            info.recycle()
        }
    }

    private fun findGalleryDialogRoot(vararg counterLabels: String): View? {
        val targets = counterLabels.toSet()
        val wmClass = Class.forName("android.view.WindowManagerGlobal")
        val wm = wmClass.getMethod("getInstance").invoke(null)
        val viewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = viewsField.get(wm) as List<View>
        return views.lastOrNull { root ->
            descendants(root).filterIsInstance<TextView>().any {
                it.text?.toString().orEmpty() in targets
            }
        }
    }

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
                val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val prev = tvs.first { it.text.toString().contains("←") }
                val next = tvs.first { it.text.toString().contains("→") }
                val a11y = captureA11yNode(iv)
                check(prev.isEnabled) { "Expected Previous enabled on 2 / 2" }
                check(!next.isEnabled) { "Expected Next disabled on 2 / 2" }
                check(
                    a11y.contentDescription.contains("Second diagram alt") &&
                        !a11y.contentDescription.contains("First diagram alt") &&
                        !a11y.contentDescription.contains("Caption one")
                ) {
                    "Unexpected image contentDescription on item 2: ${a11y.contentDescription}"
                }
                check(tvs.any { it.text.toString() == "Caption two" }) { "Expected Caption two on item 2" }
            }

            waitUntil(5_000L, diag = { "waiting for item 2 bitmap decode" }) {
                var decoded = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull() ?: return@onMain
                    val bmp = (iv.drawable as? BitmapDrawable)?.bitmap ?: return@onMain
                    val pixel = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                    decoded = Color.blue(pixel) > Color.red(pixel)
                }
                decoded
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val a11y = captureA11yNode(iv)
                check(
                    a11y.contentDescription.contains("Second diagram alt") &&
                        !a11y.contentDescription.contains("First diagram alt") &&
                        a11y.stateDescription == null
                ) {
                    "Unexpected settled accessibility node on item 2: $a11y"
                }
                tvs.first { it.text.toString().contains("←") }.performClick()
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

    fun verifiesSvgContentDocsWrappersZoomPanAbsentAssetsAndImageMaps(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val epubFile = File(target.cacheDir, "b11_svg_gallery_${System.currentTimeMillis()}.epub")
        val db = BookDatabase(target)
        var bookId: String? = null
        var activity: ReaderActivity? = null

        fun sizedPngBytes(w: Int, h: Int, color: Int): ByteArray {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(color)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            return baos.toByteArray()
        }

        try {
            val localRaster = sizedPngBytes(120, 80, Color.rgb(30, 120, 200))
            val largeRaster = sizedPngBytes(2400, 1600, Color.rgb(60, 150, 70))
            val diagramSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 600 300">
                  <title>Local SVG Diagram</title>
                  <rect x="0" y="0" width="600" height="300" fill="#223344"/>
                  <circle cx="300" cy="150" r="90" fill="#ffaa00"/>
                  <image href="local_raster.png" x="20" y="20" width="120" height="80"/>
                </svg>
            """.trimIndent().toByteArray(Charsets.UTF_8)

            val plateSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 400">
                  <title>Standalone SVG Plate</title>
                  <desc>Vector plate with local raster</desc>
                  <rect x="0" y="0" width="800" height="400" fill="#102030"/>
                  <image href="../images/local_raster.png" x="40" y="40" width="240" height="160"/>
                  <path d="M400 80 L500 320 L300 320 Z" fill="#44cc88"/>
                </svg>
            """.trimIndent().toByteArray(Charsets.UTF_8)

            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>B11 SVG And Gallery Fidelity</dc:title>
                    <dc:creator>Atomic III</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="plate1" href="plates/plate1.svg" media-type="image/svg+xml"/>
                    <item id="img_local" href="images/local_raster.png" media-type="image/png"/>
                    <item id="img_large" href="images/large_raster.png" media-type="image/png"/>
                    <item id="img_svg" href="images/diagram.svg" media-type="image/svg+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="plate1"/>
                  </spine>
                </package>
            """.trimIndent()

            val ch1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:xlink="http://www.w3.org/1999/xlink">
                  <body>
                    <h1>Gallery Fidelity Chapter</h1>
                    <p>Opening paragraph before figures.</p>
                    <figure>
                      <svg viewBox="0 0 400 200">
                        <title>Vector Wrapper Title</title>
                        <image xlink:href="images/local_raster.png"/>
                      </svg>
                      <figcaption>Wrapper caption</figcaption>
                    </figure>
                    <img src="http://127.0.0.1:1/blocked.png" alt="Blocked Remote"/>
                    <figure>
                      <img src="images/diagram.svg" alt="Local SVG diagram" usemap="#figmap"/>
                      <figcaption>SVG diagram caption</figcaption>
                    </figure>
                    <map name="figmap">
                      <area shape="rect" coords="0,0,100,100" href="#sec-notes" alt="Jump to notes"/>
                      <area shape="rect" coords="10,10,20,20" href="https://127.0.0.1:9/remote" alt="Blocked Area"/>
                    </map>
                    <figure>
                      <img src="images/large_raster.png" alt="Large bounded raster"/>
                      <figcaption>Large raster caption</figcaption>
                    </figure>
                    <figure>
                      <img src="images/absent.png" alt="Absent asset alt"/>
                      <figcaption>Absent asset alt</figcaption>
                    </figure>
                    <p id="sec-notes">Notes section target paragraph.</p>
                  </body>
                </html>
            """.trimIndent()

            writeSyntheticBinaryEpub(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/package.opf" to opf.toByteArray(),
                    "OEBPS/ch1.xhtml" to ch1.toByteArray(),
                    "OEBPS/plates/plate1.svg" to plateSvg,
                    "OEBPS/images/local_raster.png" to localRaster,
                    "OEBPS/images/large_raster.png" to largeRaster,
                    "OEBPS/images/diagram.svg" to diagramSvg,
                ),
            )

            // 1. Direct bounded rasterization check for standalone SVG content document + viewBox 2:1 scaling
            com.holos.reader.epub.EpubSession(epubFile).use { session ->
                val svgBmp = checkNotNull(session.loadImage("OEBPS/plates/plate1.svg", 1080)) {
                    "Expected standalone SVG content document to rasterize"
                }
                val aspect = svgBmp.width.toFloat() / svgBmp.height.toFloat()
                check(aspect in 1.9f..2.1f) { "Expected ~2.0 viewBox aspect ratio, got $aspect (${svgBmp.width}x${svgBmp.height})" }
                check(svgBmp.width.toLong() * svgBmp.height.toLong() <= com.holos.reader.epub.BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                    "SVG bitmap exceeded bounded pixel budget"
                }
                check(session.loadImage("http://127.0.0.1:1/blocked.png", 1080) == null) {
                    "Remote image URI must be rejected"
                }
            }

            val record = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import B11 SVG gallery EPUB fixture"
            }
            bookId = record.id

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            // Wait for chapter load & click Figure 1 (SVG wrapper)
            var initialFirstVisible = -1
            var clickedFirst = false
            waitUntil(10_000L, diag = { "waiting for SVG wrapper figure ImageView" }) {
                onMain(instrumentation) {
                    val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val tvs = descendants(lv).filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }.toList()
                        check(tvs.none { it == "Vector Wrapper Title" }) {
                            "SVG <title> leaked as spoken paragraph block!"
                        }
                        val imgView = descendants(lv).filterIsInstance<ImageView>().firstOrNull {
                            it.contentDescription?.toString()?.contains("Vector Wrapper Title") == true
                        }
                        if (imgView != null) {
                            initialFirstVisible = lv.firstVisiblePosition
                            imgView.performClick()
                            clickedFirst = true
                        }
                    }
                }
                clickedFirst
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
                        t == "1 / 4" || t == "2 / 4" || t == "3 / 4" || t == "4 / 4"
                    }
                }
            }

            waitUntil(8_000L, diag = { "waiting for gallery dialog 1 / 4" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "1 / 4" }
                }
                ready
            }

            // 2. Actual UI zoom + pan on item 1 / 4, then move Next -> 2 / 4 (local SVG + image map)
            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val zoomView = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                val zoomIn = tvs.first { it.text.toString() == "+" }
                zoomIn.performClick()
                zoomIn.performClick()
                check(zoomView.currentScale > 1.5f) { "Expected ZoomableImageView scale > 1.5, got ${zoomView.currentScale}" }
                zoomView.panBy(40f, 30f)
                check(zoomView.panOffsetX != 0f || zoomView.panOffsetY != 0f) {
                    "Expected non-zero pan offset after zooming and panning"
                }
                val next = tvs.first { it.text.toString().contains("→") }
                next.performClick()
            }

            // Wait for 2 / 4 (local SVG diagram + zoom reset + image map chip)
            waitUntil(6_000L, diag = { "waiting for gallery dialog 2 / 4 (local SVG)" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    val z = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull()
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "2 / 4" } &&
                        z?.drawable != null && z.currentScale <= 1.05f
                }
                ready
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                check(tvs.any { it.text.toString() == "Jump to notes" }) { "Expected local image map area 'Jump to notes'" }
                check(tvs.none { it.text.toString() == "Blocked Area" }) { "Remote image map area must be filtered out" }
                tvs.first { it.text.toString().contains("→") }.performClick()
            }

            // Wait for 3 / 4 (large bounded raster <= 4MP)
            waitUntil(6_000L, diag = { "waiting for gallery dialog 3 / 4 (large raster)" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    val z = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull()
                    val bd = z?.drawable as? android.graphics.drawable.BitmapDrawable
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "3 / 4" } &&
                        bd?.bitmap != null
                }
                ready
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                val z = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val bmp = (z.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                val px = bmp.width.toLong() * bmp.height.toLong()
                check(px in 1L..com.holos.reader.epub.BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                    "Expected finite bounded zoom decode <= 4MP, got ${bmp.width}x${bmp.height} ($px px)"
                }
                descendants(dlg).filterIsInstance<TextView>().first { it.text.toString().contains("→") }.performClick()
            }

            // Wait for 4 / 4 (absent asset -> stale bitmap cleared + unavailable banner visible)
            waitUntil(6_000L, diag = { "waiting for gallery dialog 4 / 4 (absent asset)" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    val z = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull()
                    val hasUnavailable = descendants(dlg).filterIsInstance<TextView>().any {
                        it.visibility == View.VISIBLE &&
                            (it.text.toString().contains("unavailable", ignoreCase = true) ||
                                it.text.toString().contains("недоступн", ignoreCase = true))
                    }
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "4 / 4" } &&
                        z?.drawable == null && hasUnavailable
                }
                ready
            }

            // Move Previous back to 3 / 4, then Close & verify scroll + reading position return
            onMain(instrumentation) {
                val dlg = checkNotNull(findDialogRoot())
                descendants(dlg).filterIsInstance<TextView>().first { it.text.toString().contains("←") }.performClick()
            }

            waitUntil(6_000L, diag = { "waiting for gallery dialog back to 3 / 4" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDialogRoot() ?: return@onMain
                    val z = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull()
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "3 / 4" } &&
                        z?.drawable != null
                }
                ready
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
            onMain(instrumentation) { activity?.finish() }
            bookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            epubFile.delete()
        }
    }

    fun verifiesGalleryAccessibilityCoherenceAcrossAsyncTransitions(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val epubFile = File(target.cacheDir, "g03_gallery_a11y_sync_${System.currentTimeMillis()}.epub")
        val db = BookDatabase(target)
        var bookId: String? = null
        var activity: ReaderActivity? = null

        try {
            val alphaBytes = pngBytes(Color.rgb(210, 45, 45))
            val betaBytes = pngBytes(Color.rgb(40, 90, 215))

            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>G03 Gallery Accessibility Sync</dc:title>
                    <dc:creator>Atomic VIII</dc:creator>
                    <dc:language>en</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="img1" href="images/alpha.png" media-type="image/png"/>
                    <item id="img2" href="images/beta.png" media-type="image/png"/>
                  </manifest>
                  <spine><itemref idref="ch1"/></spine>
                </package>
            """.trimIndent()

            val ch1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                  <body>
                    <h1>Gallery Sync Chapter</h1>
                    <p>Introductory paragraph before illustrations.</p>
                    <figure>
                      <img src="images/alpha.png" alt="Alpha red chart alt"/>
                      <figcaption>Alpha red caption</figcaption>
                    </figure>
                    <figure>
                      <img src="images/beta.png" alt="Beta blue map alt"/>
                      <figcaption>Beta blue caption</figcaption>
                    </figure>
                    <figure>
                      <img src="images/missing_gamma.png" alt="Gamma absent sketch alt"/>
                      <figcaption>Gamma absent caption</figcaption>
                    </figure>
                    <p>Closing paragraph.</p>
                  </body>
                </html>
            """.trimIndent()

            writeSyntheticBinaryEpub(
                epubFile,
                mapOf(
                    "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
                    "OEBPS/package.opf" to opf.toByteArray(),
                    "OEBPS/ch1.xhtml" to ch1.toByteArray(),
                    "OEBPS/images/alpha.png" to alphaBytes,
                    "OEBPS/images/beta.png" to betaBytes,
                ),
            )

            val record = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import G03 gallery sync EPUB fixture"
            }
            bookId = record.id

            val intent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderActivity
            val reader = checkNotNull(activity)

            var initialFirstVisible = -1
            var clickedAlpha = false
            waitUntil(10_000L, diag = { "waiting for Alpha illustration ImageView" }) {
                onMain(instrumentation) {
                    val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val imgView = descendants(lv).filterIsInstance<ImageView>().firstOrNull {
                            it.contentDescription?.toString()?.contains("Alpha red chart alt") == true
                        }
                        if (imgView != null) {
                            initialFirstVisible = lv.firstVisiblePosition
                            imgView.performClick()
                            clickedAlpha = true
                        }
                    }
                }
                clickedAlpha
            }

            fun findDlg(): View? = findGalleryDialogRoot("1 / 3", "2 / 3", "3 / 3")

            waitUntil(8_000L, diag = { "waiting for gallery dialog 1 / 3" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDlg() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull()
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text?.toString() == "1 / 3" } &&
                        iv?.drawable != null
                }
                ready
            }

            // 1. Slow second decode: gate Beta decode, click Next, inspect mid-decode coherent loading state
            val slowBetaEntered = CountDownLatch(1)
            val slowBetaRelease = CountDownLatch(1)
            reader.galleryImageLoaderForTest = { path, _, defaultLoader ->
                if (path.endsWith("beta.png")) {
                    slowBetaEntered.countDown()
                    slowBetaRelease.await(5, TimeUnit.SECONDS)
                }
                defaultLoader()
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                tvs.first { it.text.toString().contains("→") }.performClick()
            }
            check(slowBetaEntered.await(5, TimeUnit.SECONDS)) { "Timed out waiting for slow Beta decode to start" }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val pb = descendants(dlg).filterIsInstance<ProgressBar>().first()
                val a11y = captureA11yNode(iv)
                val counterNode = captureA11yNode(tvs.first { it.text.toString() == "2 / 3" })

                check(tvs.any { it.text.toString() == "Beta blue caption" }) { "Expected Beta caption during slow decode" }
                check(counterNode.contentDescription.contains("2")) { "Unexpected counter accessibility: $counterNode" }
                check(iv.drawable == null) { "Stale Alpha drawable was NOT cleared during slow Beta decode!" }
                check(pb.visibility == View.VISIBLE) { "Expected loading indicator visible during slow Beta decode" }
                check(
                    a11y.contentDescription.contains("Beta blue map alt") &&
                        !a11y.contentDescription.contains("Alpha red chart alt") &&
                        !a11y.contentDescription.contains("Alpha red caption")
                ) {
                    "Stale or mismatched accessibility description during slow Beta decode: $a11y"
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    check(!a11y.stateDescription.isNullOrBlank()) {
                        "Expected loading stateDescription on API 30+ during slow decode, got: $a11y"
                    }
                }
            }

            // Release slow Beta decode and verify settled state + blue pixels
            slowBetaRelease.countDown()
            waitUntil(5_000L, diag = { "waiting for Beta decode settlement" }) {
                var settled = false
                onMain(instrumentation) {
                    val dlg = findDlg() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull() ?: return@onMain
                    val bmp = (iv.drawable as? BitmapDrawable)?.bitmap ?: return@onMain
                    val px = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                    settled = Color.blue(px) > Color.red(px)
                }
                settled
            }
            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val pb = descendants(dlg).filterIsInstance<ProgressBar>().first()
                val a11y = captureA11yNode(iv)
                check(pb.visibility == View.GONE) { "Expected loading indicator hidden after Beta decode" }
                check(
                    a11y.contentDescription.contains("Beta blue map alt") &&
                        !a11y.contentDescription.contains("Alpha red chart alt") &&
                        a11y.stateDescription == null
                ) {
                    "Unexpected settled Beta accessibility node: $a11y"
                }
            }

            // Return to 1 / 3 before rapid Next -> Previous test
            reader.galleryImageLoaderForTest = null
            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                descendants(dlg).filterIsInstance<TextView>().first { it.text.toString().contains("←") }.performClick()
            }
            waitUntil(5_000L, diag = { "waiting for return to 1 / 3" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDlg() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull() ?: return@onMain
                    val bmp = (iv.drawable as? BitmapDrawable)?.bitmap ?: return@onMain
                    val px = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text.toString() == "1 / 3" } &&
                        Color.red(px) > Color.blue(px)
                }
                ready
            }

            // 2. Rapid Next -> Previous: gate Beta decode, click Next then immediately Previous;
            // let Alpha complete first, then release stale Beta and confirm stale Beta cannot overwrite Alpha
            val rapidBetaEntered = CountDownLatch(1)
            val rapidBetaRelease = CountDownLatch(1)
            val rapidBetaFinished = CountDownLatch(1)
            reader.galleryImageLoaderForTest = { path, _, defaultLoader ->
                if (path.endsWith("beta.png")) {
                    rapidBetaEntered.countDown()
                    rapidBetaRelease.await(5, TimeUnit.SECONDS)
                    val bmp = defaultLoader()
                    rapidBetaFinished.countDown()
                    bmp
                } else {
                    defaultLoader()
                }
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val tvs = descendants(dlg).filterIsInstance<TextView>().toList()
                tvs.first { it.text.toString().contains("→") }.performClick()
                tvs.first { it.text.toString().contains("←") }.performClick()
            }
            check(rapidBetaEntered.await(5, TimeUnit.SECONDS)) { "Expected gated Beta decode to enter" }

            waitUntil(5_000L, diag = { "waiting for Alpha settle after rapid Next->Previous" }) {
                var settled = false
                onMain(instrumentation) {
                    val dlg = findDlg() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull() ?: return@onMain
                    val bmp = (iv.drawable as? BitmapDrawable)?.bitmap ?: return@onMain
                    val px = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                    settled = descendants(dlg).filterIsInstance<TextView>().any { it.text.toString() == "1 / 3" } &&
                        Color.red(px) > Color.blue(px)
                }
                settled
            }

            // Release stale Beta decode and ensure it does NOT overwrite Alpha
            rapidBetaRelease.countDown()
            check(rapidBetaFinished.await(5, TimeUnit.SECONDS)) { "Timed out waiting for stale Beta decode thread" }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(120L)

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().first()
                val bmp = checkNotNull((iv.drawable as? BitmapDrawable)?.bitmap) { "Expected Alpha bitmap intact" }
                val px = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                val a11y = captureA11yNode(iv)
                check(Color.red(px) > Color.blue(px)) { "Stale Beta bitmap overwrote Alpha after rapid Next->Previous!" }
                check(
                    a11y.contentDescription.contains("Alpha red chart alt") &&
                        !a11y.contentDescription.contains("Beta blue map alt")
                ) {
                    "Stale Beta description overwrote Alpha after rapid Next->Previous: $a11y"
                }
            }

            // 3. Missing image (3 / 3): verify stale drawable cleared immediately and unavailable state is coherent
            reader.galleryImageLoaderForTest = null
            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val nextBtn = descendants(dlg).filterIsInstance<TextView>().first { it.text.toString().contains("→") }
                nextBtn.performClick() // 2 / 3
                nextBtn.performClick() // 3 / 3 (missing_gamma.png)
            }
            waitUntil(5_000L, diag = { "waiting for missing Gamma item 3 / 3 unavailable state" }) {
                var ready = false
                onMain(instrumentation) {
                    val dlg = findDlg() ?: return@onMain
                    val iv = descendants(dlg).filterIsInstance<ZoomableImageView>().firstOrNull() ?: return@onMain
                    val hasUnavailable = descendants(dlg).filterIsInstance<TextView>().any {
                        it.visibility == View.VISIBLE &&
                            (it.text.toString().contains("unavailable", ignoreCase = true) ||
                                it.text.toString().contains("недоступн", ignoreCase = true))
                    }
                    val a11y = captureA11yNode(iv)
                    ready = descendants(dlg).filterIsInstance<TextView>().any { it.text.toString() == "3 / 3" } &&
                        iv.drawable == null &&
                        hasUnavailable &&
                        a11y.contentDescription.contains("Gamma absent sketch alt") &&
                        !a11y.contentDescription.contains("Beta blue map alt") &&
                        !a11y.contentDescription.contains("Alpha red chart alt")
                }
                ready
            }

            // 4. Close-during-decode: gate Beta decode, click Previous to 2 / 3, click Close while decode is blocked,
            // release decode and verify closed dialog is NOT mutated and scroll returns cleanly
            val closeBetaEntered = CountDownLatch(1)
            val closeBetaRelease = CountDownLatch(1)
            val closeBetaFinished = CountDownLatch(1)
            reader.galleryImageLoaderForTest = { path, _, defaultLoader ->
                if (path.endsWith("beta.png")) {
                    closeBetaEntered.countDown()
                    closeBetaRelease.await(5, TimeUnit.SECONDS)
                    val bmp = defaultLoader()
                    closeBetaFinished.countDown()
                    bmp
                } else {
                    defaultLoader()
                }
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                descendants(dlg).filterIsInstance<TextView>().first { it.text.toString().contains("←") }.performClick()
            }
            check(closeBetaEntered.await(5, TimeUnit.SECONDS)) { "Timed out waiting for close-during-decode Beta to start" }

            onMain(instrumentation) {
                val dlg = checkNotNull(findDlg())
                val closeBtn = descendants(dlg).filterIsInstance<TextView>().first {
                    val t = it.text?.toString().orEmpty()
                    t.equals("Close", ignoreCase = true) || t.equals("Закрити", ignoreCase = true)
                }
                closeBtn.performClick()
            }

            waitUntil(5_000L, diag = { "waiting for gallery dismiss during decode" }) {
                var dismissed = false
                onMain(instrumentation) { dismissed = (findDlg() == null) }
                dismissed
            }

            val commitsAtDismiss = reader.galleryDecodeCommitCountForTest.get()
            closeBetaRelease.countDown()
            check(closeBetaFinished.await(5, TimeUnit.SECONDS)) { "Timed out waiting for dismissed Beta decode thread" }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(150L)

            val commitsAfterRelease = reader.galleryDecodeCommitCountForTest.get()
            check(commitsAfterRelease == commitsAtDismiss) {
                "Late decode mutated closed gallery dialog! commitsAtDismiss=$commitsAtDismiss, after=$commitsAfterRelease"
            }

            onMain(instrumentation) {
                check(findDlg() == null) { "Gallery dialog unexpectedly reappeared after close-during-decode" }
                val lv = descendants(reader.window.decorView).filterIsInstance<ListView>().first()
                check(lv.firstVisiblePosition == initialFirstVisible) {
                    "Expected scroll position $initialFirstVisible after close-during-decode, got ${lv.firstVisiblePosition}"
                }
            }
        } finally {
            activity?.galleryImageLoaderForTest = null
            onMain(instrumentation) { activity?.finish() }
            bookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            epubFile.delete()
        }
    }
}
