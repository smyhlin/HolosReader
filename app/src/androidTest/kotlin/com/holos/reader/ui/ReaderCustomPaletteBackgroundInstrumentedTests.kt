package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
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

object ReaderCustomPaletteBackgroundInstrumentedTests {

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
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

    private fun saveShot(instrumentation: Instrumentation, name: String) {
        val dir = instrumentation.targetContext.getExternalFilesDir("b08_shots") ?: return
        dir.mkdirs()
        val bmp = instrumentation.uiAutomation.takeScreenshot() ?: return
        try {
            File(dir, "$name.png").outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun pngBytes(color: Int, width: Int = 160, height: Int = 120): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun writeSyntheticEpubWithIllustration(file: File, illustrationPng: ByteArray) {
        file.parentFile?.mkdirs()
        val xmlDecl = "<" + "?xml version=\"1.0\" encoding=\"UTF-8\"?" + ">"
        val entries = linkedMapOf(
            "META-INF/container.xml" to (
                "$xmlDecl\n" +
                    "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">" +
                    "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles>" +
                    "</container>"
                ).toByteArray(Charsets.UTF_8),
            "OEBPS/content.opf" to (
                "$xmlDecl\n" +
                    "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"uid\">" +
                    "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
                    "<dc:identifier id=\"uid\">b08-img</dc:identifier>" +
                    "<dc:title>B08 Illustration Book</dc:title>" +
                    "<dc:description>Library contrast fixture</dc:description>" +
                    "<dc:creator>Holos</dc:creator><dc:language>uk</dc:language></metadata>" +
                    "<manifest><item id=\"ch1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>" +
                    "<item id=\"img1\" href=\"images/fig1.png\" media-type=\"image/png\"/></manifest>" +
                    "<spine><itemref idref=\"ch1\"/></spine></package>"
                ).toByteArray(Charsets.UTF_8),
            "OEBPS/ch1.xhtml" to (
                "$xmlDecl\n" +
                    "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>Chapter 1</title></head><body>" +
                    "<h1>Chapter 1 Illustration</h1>" +
                    "<p>First paragraph verifying custom reader palette, contrast, and background rendering.</p>" +
                    "<p><img src=\"images/fig1.png\" alt=\"Test illustration\"/></p>" +
                    "<p>Second paragraph after the inline illustration stays crisp and legible.</p>" +
                    "</body></html>"
                ).toByteArray(Charsets.UTF_8),
            "OEBPS/images/fig1.png" to illustrationPng,
        )
        ZipOutputStream(file.outputStream()).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            })
            zos.write(mimeBytes)
            zos.closeEntry()
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }
        }
    }

    fun librarySearchAndDescriptionsRemainReadable(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val oldTheme = prefs.theme
        val oldLanguage = prefs.appLanguage
        val wasGrid = prefs.isGridView
        val db = BookDatabase(ctx)
        val file = File.createTempFile("library-contrast", ".epub", ctx.cacheDir)
        var bookId: String? = null
        try {
            writeSyntheticEpubWithIllustration(file, pngBytes(0xff697855.toInt()))
            bookId = db.importFromUri(android.net.Uri.fromFile(file), file.name).id
            prefs.isGridView = false
            for (theme in ReaderTheme.entries) {
                prefs.theme = theme
                prefs.appLanguage = if (theme.ordinal % 2 == 0) AppStrings.LANG_EN else AppStrings.LANG_UK
                val palette = UiTheme.palette(theme)
                val intent = Intent(ctx, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val library = instrumentation.startActivitySync(intent) as LibraryActivity
                try {
                    fun texts() = descendants(library.window.decorView).filterIsInstance<TextView>()
                    waitUntil(diag = { "Library description not visible for $theme" }) {
                        var ready = false
                        onMain(instrumentation) {
                            ready = texts().any { it.isShown && it.text.toString() == "Library contrast fixture" }
                        }
                        ready
                    }
                    onMain(instrumentation) {
                        val search = texts().filterIsInstance<android.widget.EditText>().first { it.isShown }
                        val description = texts().first { it.text.toString() == "Library contrast fixture" }
                        check(!search.hint.isNullOrEmpty() && search.text.isEmpty())
                        check(ReaderCustomPalettePolicy.contrastRatio(search.currentHintTextColor, palette.cardBg) >= 4.5)
                        check(ReaderCustomPalettePolicy.contrastRatio(description.currentTextColor, palette.canvasBg) >= 4.5)
                        search.setText("B08")
                        check(ReaderCustomPalettePolicy.contrastRatio(search.currentTextColor, palette.cardBg) >= 4.5)
                        search.setText("")
                    }
                    instrumentation.waitForIdleSync()
                    if (theme == ReaderTheme.LIGHT || theme == ReaderTheme.DARK) {
                        instrumentation.uiAutomation.waitForIdle(300, 5_000)
                        saveShot(instrumentation, "library_$theme")
                    }
                } finally {
                    onMain(instrumentation) { library.finish() }
                    instrumentation.waitForIdleSync()
                }
            }
        } finally {
            prefs.theme = oldTheme
            prefs.appLanguage = oldLanguage
            prefs.isGridView = wasGrid
            bookId?.let { db.deleteBooks(listOf(it)) }
            file.delete()
        }
    }

    fun verifiesUpgradedPrefsCustomPaletteContrastRotationsLocalesAndReset(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val rawPrefs = target.applicationContext.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)

        val origTheme = prefs.theme
        val origLang = prefs.appLanguage
        val origFollow = prefs.readerThemeFollowsLibrary
        val origOverride = prefs.readerThemeOverride
        val origCustomEnabled = prefs.readerCustomPaletteEnabled
        val origCustomBg = prefs.readerCustomBgColor
        val origCustomText = prefs.readerCustomTextColor
        val origCustomAccent = prefs.readerCustomAccentColor
        val origBgMode = prefs.readerBackgroundMode
        val origBgDim = prefs.readerBackgroundDimming

        var activity: ReaderSettingsActivity? = null
        try {
            // 1. Upgraded 6.0.0 shared preference (legacy "theme" only)
            rawPrefs.edit()
                .putInt("theme", ReaderTheme.SEPIA.id)
                .remove("reader_theme_follows_library")
                .remove("reader_theme_override")
                .remove("reader_custom_palette_enabled")
                .remove("reader_bg_mode")
                .remove("reader_bg_image_path")
                .remove("reader_bg_dimming")
                .commit()

            check(prefs.readerThemeFollowsLibrary) { "Upgraded install must default readerThemeFollowsLibrary=true" }
            check(prefs.effectiveReaderTheme == ReaderTheme.SEPIA) {
                "Upgraded install must follow Library theme SEPIA, got ${prefs.effectiveReaderTheme}"
            }
            check(!prefs.effectiveReaderCustomPaletteActive) { "Custom palette must default OFF on upgraded install" }
            check(prefs.effectiveReaderBackgroundMode == ReaderBackgroundMode.NONE) {
                "Background mode must default NONE on upgraded install"
            }

            // 2. EN locale + low-contrast custom palette + live preview + contrast badge
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.readerThemeFollowsLibrary = false
            prefs.readerCustomPaletteEnabled = true
            prefs.readerCustomBgColor = 0xFF202024.toInt()
            prefs.readerCustomTextColor = 0xFF323238.toInt()
            prefs.readerCustomAccentColor = 0xFF4F8BFF.toInt()

            val intent = Intent(target, ReaderSettingsActivity::class.java)
                .putExtra(ReaderSettingsActivity.EXTRA_AS_SHEET, true)
                .putExtra(ReaderSettingsActivity.EXTRA_TAB_INDEX, 2)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val settings = checkNotNull(activity)
            instrumentation.waitForIdleSync()

            check(prefs.theme == ReaderTheme.SEPIA) { "Library theme must remain SEPIA, got ${prefs.theme}" }
            onMain(instrumentation) {
                val badge = descendants(settings.window.decorView).firstOrNull { it.tag == "custom_palette_contrast_badge" } as? TextView
                checkNotNull(badge) { "Expected live contrast badge in Theme tab" }
                val badgeTxt = badge.text?.toString().orEmpty()
                check(badgeTxt.contains("Low contrast", ignoreCase = true)) {
                    "Expected EN low-contrast warning in badge, got '$badgeTxt'"
                }
                val preview = descendants(settings.window.decorView).firstOrNull { it.tag == "custom_palette_live_preview" }
                checkNotNull(preview) { "Expected live preview card in Theme tab" }
                preview.parent?.requestChildFocus(preview, preview)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250L)
            saveShot(instrumentation, "theme_low_contrast_en")

            // 3. Switch to UK locale + high-contrast custom palette + Landscape & Portrait rotations
            prefs.appLanguage = AppStrings.LANG_UK
            prefs.readerCustomBgColor = 0xFF101820.toInt()
            prefs.readerCustomTextColor = 0xFFF2F5F8.toInt()
            prefs.readerCustomAccentColor = 0xFF5DA9FF.toInt()
            onMain(instrumentation) {
                settings.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(400L)
            onMain(instrumentation) { settings.finish() }
            instrumentation.waitForIdleSync()

            activity = instrumentation.startActivitySync(intent) as ReaderSettingsActivity
            val settingsUk = checkNotNull(activity)
            instrumentation.waitForIdleSync()
            onMain(instrumentation) {
                val badge = descendants(settingsUk.window.decorView).firstOrNull { it.tag == "custom_palette_contrast_badge" } as? TextView
                checkNotNull(badge) { "Expected live contrast badge in UK Theme tab" }
                val badgeTxt = badge.text?.toString().orEmpty()
                check(badgeTxt.contains("WCAG AAA", ignoreCase = true)) {
                    "Expected UK WCAG AAA readout, got '$badgeTxt'"
                }
                val preview = descendants(settingsUk.window.decorView).firstOrNull { it.tag == "custom_palette_live_preview" }
                preview?.parent?.requestChildFocus(preview, preview)
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(250L)
            saveShot(instrumentation, "theme_high_contrast_uk")
            onMain(instrumentation) {
                settingsUk.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            instrumentation.waitForIdleSync()

            // 4. Switch Follow Library ON -> OFF -> Reset Reader theme
            prefs.readerThemeFollowsLibrary = true
            check(!prefs.effectiveReaderCustomPaletteActive) { "Follow ON must disable custom Reader palette" }
            check(UiTheme.readerPalette(prefs) == UiTheme.palette(ReaderTheme.SEPIA)) {
                "Follow ON must match Library SEPIA palette"
            }
            prefs.readerThemeFollowsLibrary = false
            check(prefs.effectiveReaderCustomPaletteActive) { "Follow OFF must restore custom Reader palette" }
            check(UiTheme.readerPalette(prefs).canvasBg == 0xFF101820.toInt()) {
                "Follow OFF must restore custom Reader bg"
            }
            check(prefs.theme == ReaderTheme.SEPIA) { "Library theme must remain SEPIA after follow toggles" }

            // 5. Reader-only Reset
            ReaderBackgroundStore.clearAllReaderBackgrounds(target, prefs)
            prefs.resetReaderThemeToLibrary()
            check(prefs.readerThemeFollowsLibrary) { "Reset must re-enable readerThemeFollowsLibrary" }
            check(!prefs.readerCustomPaletteEnabled) { "Reset must disable custom palette" }
            check(prefs.effectiveReaderBackgroundMode == ReaderBackgroundMode.NONE) { "Reset must clear background" }
            check(prefs.theme == ReaderTheme.SEPIA) { "Reset must NOT alter Library theme SEPIA" }
        } finally {
            prefs.appLanguage = origLang
            prefs.theme = origTheme
            prefs.readerCustomPaletteEnabled = origCustomEnabled
            prefs.readerCustomBgColor = origCustomBg
            prefs.readerCustomTextColor = origCustomText
            prefs.readerCustomAccentColor = origCustomAccent
            prefs.readerBackgroundMode = origBgMode
            prefs.readerBackgroundDimming = origBgDim
            if (origFollow) prefs.resetReaderThemeToLibrary() else prefs.readerThemeOverride = origOverride
            onMain(instrumentation) { activity?.finish() }
        }
    }

    fun verifiesBackgroundBoundedDecodeFallbackPersistenceRemovalAndIllustrations(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val prefs = ReaderPreferences(target)
        val db = BookDatabase(target)

        val origTheme = prefs.theme
        val origFollow = prefs.readerThemeFollowsLibrary
        val origOverride = prefs.readerThemeOverride
        val origCustomEnabled = prefs.readerCustomPaletteEnabled
        val origCustomBg = prefs.readerCustomBgColor
        val origCustomText = prefs.readerCustomTextColor
        val origCustomAccent = prefs.readerCustomAccentColor
        val origBgMode = prefs.readerBackgroundMode
        val origBgDim = prefs.readerBackgroundDimming

        val tempDir = File(target.cacheDir, "b08_bg_test").apply { mkdirs() }
        val invalidFile = File(tempDir, "invalid.jpg")
        val largeImageFile = File(tempDir, "large_legit.jpg")
        val epubFile = File(tempDir, "b08_illustration.epub")
        var bookId: String? = null
        var reader: ReaderActivity? = null
        var library: LibraryActivity? = null

        try {
            prefs.theme = ReaderTheme.LIGHT
            prefs.resetReaderThemeToLibrary()

            // 1. Invalid image file -> rejected cleanly, solid color remains
            invalidFile.writeBytes("not a valid image payload 1234567890".toByteArray())
            val invalidRes = ReaderBackgroundStore.importFromFile(target, invalidFile, prefs)
            check(invalidRes is ReaderBackgroundStore.ImportResult.InvalidImage) {
                "Expected InvalidImage for corrupt file, got $invalidRes"
            }
            check(ReaderBackgroundStore.loadActiveBackground(target, prefs) == null) {
                "Invalid import must leave active background null (solid fallback)"
            }

            // 2. Large legitimate image (3200x2400) -> bounded decode <= 1600px + persisted in filesDir
            val bigBmp = Bitmap.createBitmap(3200, 2400, Bitmap.Config.ARGB_8888)
            bigBmp.eraseColor(0xFF4A6B82.toInt())
            largeImageFile.outputStream().use { out ->
                bigBmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            bigBmp.recycle()

            val importRes = ReaderBackgroundStore.importFromFile(target, largeImageFile, prefs)
            check(importRes is ReaderBackgroundStore.ImportResult.Success) {
                "Expected Success for large legitimate image, got $importRes"
            }
            check(importRes.width <= ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX &&
                importRes.height <= ReaderCustomPalettePolicy.MAX_DECODE_DIMENSION_PX) {
                "Decoded image exceeded bound: ${importRes.width}x${importRes.height}"
            }
            largeImageFile.delete()
            val storedFile = File(importRes.path)
            check(storedFile.exists() && storedFile.length() > 0L) { "Persisted background copy missing" }
            val reloaded = ReaderBackgroundStore.loadActiveBackground(target, prefs)
            check(reloaded?.bitmap != null) { "Expected persisted background to load after source deletion" }

            // 3. Corrupt stored file -> graceful solid-color fallback (no crash)
            storedFile.writeBytes("corrupted-bytes".toByteArray())
            val fallback = ReaderBackgroundStore.loadActiveBackground(target, prefs)
            check(fallback == null) { "Corrupt stored background must fall back to null (solid color)" }

            // Re-create & import valid large image for live Reader illustration test
            val bigBmp2 = Bitmap.createBitmap(2400, 1800, Bitmap.Config.ARGB_8888)
            bigBmp2.eraseColor(0xFF3E5C4A.toInt())
            largeImageFile.outputStream().use { out ->
                bigBmp2.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            bigBmp2.recycle()
            val reimport = ReaderBackgroundStore.importFromFile(target, largeImageFile, prefs)
            check(reimport is ReaderBackgroundStore.ImportResult.Success) { "Re-import failed: $reimport" }
            largeImageFile.delete()

            // 4. Create synthetic EPUB with a distinct teal (#FF1299AA) inline illustration
            val illustrationColor = 0xFF1299AA.toInt()
            writeSyntheticEpubWithIllustration(epubFile, pngBytes(illustrationColor, 200, 140))
            val record = checkNotNull(db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)) {
                "Failed to import synthetic EPUB fixture"
            }
            val id = record.id
            bookId = id

            // Launch Reader with Follow Library = ON (baseline solid LIGHT, no background)
            prefs.readerThemeFollowsLibrary = true
            prefs.invertImagesInDark = false
            val readerIntent = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            reader = instrumentation.startActivitySync(readerIntent) as ReaderActivity
            val readerAct = checkNotNull(reader)
            instrumentation.waitForIdleSync()

            var beforePixel = 0
            waitUntil(10_000L, diag = { "Waiting for inline illustration BEFORE custom bg" }) {
                var ready = false
                onMain(instrumentation) {
                    val lv = descendants(readerAct.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val iv = descendants(lv).filterIsInstance<ImageView>().firstOrNull {
                            (it.drawable as? BitmapDrawable)?.bitmap != null
                        }
                        val bmp = (iv?.drawable as? BitmapDrawable)?.bitmap
                        if (bmp != null) {
                            beforePixel = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                            check(iv.colorFilter == null) { "Baseline illustration should have no colorFilter" }
                            ready = true
                        }
                    }
                }
                ready
            }
            check(beforePixel == illustrationColor) {
                "Expected baseline illustration pixel ${Integer.toHexString(illustrationColor)}, got ${Integer.toHexString(beforePixel)}"
            }
            saveShot(instrumentation, "reader_before_illustration")

            // Enable Custom Reader Palette + Local Background Image + Dimming 45%, reopen Reader
            onMain(instrumentation) { readerAct.finish() }
            instrumentation.waitForIdleSync()

            prefs.readerThemeFollowsLibrary = false
            prefs.readerCustomPaletteEnabled = true
            prefs.readerCustomBgColor = 0xFF1A1F26.toInt()
            prefs.readerCustomTextColor = 0xFFF0ECE2.toInt()
            prefs.readerCustomAccentColor = 0xFFE5A44D.toInt()
            prefs.readerBackgroundMode = ReaderBackgroundMode.LOCAL_IMAGE.key
            prefs.readerBackgroundDimming = 45

            reader = instrumentation.startActivitySync(readerIntent) as ReaderActivity
            val readerAfter = checkNotNull(reader)
            instrumentation.waitForIdleSync()

            var afterPixel = 0
            waitUntil(10_000L, diag = { "Waiting for inline illustration AFTER custom palette + bg" }) {
                var ready = false
                onMain(instrumentation) {
                    val bgIv = descendants(readerAfter.window.decorView).firstOrNull { it.tag == "reader_bg_image_view" } as? ImageView
                    val dimV = descendants(readerAfter.window.decorView).firstOrNull { it.tag == "reader_bg_dim_view" }
                    check(bgIv?.visibility == View.VISIBLE) { "Expected reader_bg_image_view VISIBLE" }
                    check(dimV?.visibility == View.VISIBLE) { "Expected reader_bg_dim_view VISIBLE" }

                    val lv = descendants(readerAfter.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val iv = descendants(lv).filterIsInstance<ImageView>().firstOrNull {
                            (it.drawable as? BitmapDrawable)?.bitmap != null
                        }
                        val bmp = (iv?.drawable as? BitmapDrawable)?.bitmap
                        if (bmp != null) {
                            afterPixel = bmp.getPixel(bmp.width / 2, bmp.height / 2)
                            check(iv.colorFilter == null) { "Custom palette/bg must NOT apply colorFilter to illustration" }
                            ready = true
                        }
                    }
                }
                ready
            }
            check(afterPixel == beforePixel) {
                "Inline illustration pixel changed! before=${Integer.toHexString(beforePixel)} after=${Integer.toHexString(afterPixel)}"
            }
            saveShot(instrumentation, "reader_after_custom_bg_illustration")

            // Verify Library palette remained LIGHT and untouched
            check(prefs.theme == ReaderTheme.LIGHT) { "Library prefs.theme mutated! Expected LIGHT, got ${prefs.theme}" }
            val libIntent = Intent(target, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            library = instrumentation.startActivitySync(libIntent) as LibraryActivity
            val libAct = checkNotNull(library)
            instrumentation.waitForIdleSync()
            onMain(instrumentation) {
                check(UiTheme.palette(prefs.theme).canvasBg == UiTheme.palette(ReaderTheme.LIGHT).canvasBg) {
                    "Library palette canvasBg must remain LIGHT"
                }
                check(descendants(libAct.window.decorView).none { it.tag == "reader_bg_image_view" }) {
                    "Library must never host reader background view"
                }
            }
            saveShot(instrumentation, "library_untouched")

            // 5. Explicit background removal
            ReaderBackgroundStore.removeLocalImage(target, prefs)
            check(prefs.readerBackgroundImagePath == null) { "Expected image path cleared after removal" }
            check(prefs.effectiveReaderBackgroundMode == ReaderBackgroundMode.NONE) {
                "Expected background mode NONE after removal"
            }
            check(!File(reimport.path).exists()) { "Expected persisted background file deleted after removal" }
        } finally {
            ReaderBackgroundStore.clearAllReaderBackgrounds(target, prefs)
            prefs.theme = origTheme
            prefs.readerCustomPaletteEnabled = origCustomEnabled
            prefs.readerCustomBgColor = origCustomBg
            prefs.readerCustomTextColor = origCustomText
            prefs.readerCustomAccentColor = origCustomAccent
            prefs.readerBackgroundMode = origBgMode
            prefs.readerBackgroundDimming = origBgDim
            if (origFollow) prefs.resetReaderThemeToLibrary() else prefs.readerThemeOverride = origOverride
            onMain(instrumentation) {
                library?.finish()
                reader?.finish()
            }
            bookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            tempDir.deleteRecursively()
        }
    }
}
