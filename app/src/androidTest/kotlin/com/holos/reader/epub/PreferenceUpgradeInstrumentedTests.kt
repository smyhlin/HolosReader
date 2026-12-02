package com.holos.reader.epub

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.ui.ReaderActivity
import com.holos.reader.ui.ReaderSettingsActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Atomic IV C02: Verifies signed-compatible in-place upgrades from preference data
 * persisted by pre-58565088 PortableLibraryBackup restore, plus clean v13 restore,
 * already-correct values, missing keys, restart recovery, legacy archive import,
 * and overlapping-generation SQLite behavior.
 */
object PreferenceUpgradeInstrumentedTests {
    private const val TAG = "C02PrefsUpgrade"
    private const val BOOK_ID = "c02-upgrade-book"

    private fun writeSyntheticEpub(file: File) {
        file.parentFile?.mkdirs()
        val xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk">
              <head><title>C02 Upgrade Fixture</title></head>
              <body>
                <h1>Chapter One</h1>
                <p>— Привіт, — тихо сказав Тарас, — перевіряємо оновлення налаштувань.</p>
                <p>Другий абзац для перевірки лінійки читання, діалогів, палітри та цілей читання.</p>
              </body>
            </html>
        """.trimIndent()
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">c02-upgrade-fixture</dc:identifier>
                <dc:title>C02 Preference Upgrade Fixture</dc:title>
                <dc:language>uk</dc:language>
              </metadata>
              <manifest>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              </manifest>
              <spine>
                <itemref idref="ch1"/>
              </spine>
            </package>
        """.trimIndent()
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Chapter One</a></li></ol></nav></body>
            </html>
        """.trimIndent()
        val container = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
        """.trimIndent()

        ZipOutputStream(FileOutputStream(file)).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mime)
            zos.closeEntry()
            fun put(name: String, body: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put("META-INF/container.xml", container)
            put("OEBPS/content.opf", opf)
            put("OEBPS/nav.xhtml", nav)
            put("OEBPS/ch1.xhtml", xhtml)
        }
    }

    /**
     * Stage step for in-place upgrade test: run on the UNMODIFIED pre-58565088 (65725776) APK.
     * Seeds palette, background, reading ruler, dialogue style, and goal preferences,
     * exports via PortableLibraryBackup, and restores via PortableLibraryBackup.restoreArchive.
     */
    fun stagePre58565088Upgrade(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val prefs = ReaderPreferences(ctx)
        val db = BookDatabase(ctx)
        try {
            // Seed synthetic preferences across all categories
            prefs.appLanguage = "EN"
            prefs.theme = ReaderTheme.DARK
            prefs.readerThemeFollowsLibrary = false
            prefs.readerThemeOverride = ReaderTheme.SEPIA
            prefs.readerCustomPaletteEnabled = true
            prefs.readerCustomBgColor = 0xFFF4ECD8.toInt()
            prefs.readerCustomTextColor = 0xFF2B2118.toInt()
            prefs.readerCustomAccentColor = 0xFF9A3412.toInt()
            prefs.readerBackgroundMode = "paper_grain"
            prefs.readerBackgroundDimming = 35
            prefs.fontSizeSp = 21f
            prefs.fontWeight = 500
            prefs.lineSpacingMult = 1.6f
            prefs.ttsHighlightColor = 0xFF3366CC.toInt()
            prefs.highlightDialogues = true
            prefs.dialogueBackgroundEnabled = true
            prefs.dialogueBackgroundColor = 0xFF334455.toInt()
            prefs.dialogueTextColor = 0xFF112233.toInt()
            prefs.dialogueFontWeight = "BOLD"
            prefs.readingRulerEnabled = true
            prefs.readingRulerLineCount = 3
            prefs.readingRulerColor = 0xFF228855.toInt()
            prefs.readingRulerOpacityPct = 35
            prefs.readingRulerPositionFraction = 0.42f
            prefs.dailyGoalMinutes = 45
            prefs.weeklyGoalMinutes = 240
            prefs.hideStreaks = true
            prefs.hideGoalNotifications = true
            prefs.readingInactivityTimeoutSec = 420

            // Import a synthetic EPUB so ReaderActivity has a real book to open after upgrade
            val epubFile = File(ctx.cacheDir, "$BOOK_ID.epub")
            writeSyntheticEpub(epubFile)
            val imported = db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name)
            Log.i(TAG, "STAGE_IMPORTED_BOOK id=${imported.id}")

            // Export and restore through the target APK's real PortableLibraryBackup path
            val backupFile = File(ctx.cacheDir, "c02_pre58565088_backup.zip")
            FileOutputStream(backupFile).use { fos ->
                PortableLibraryBackup.exportArchive(
                    store = db.createBackupStore(prefs),
                    output = fos,
                    includePublications = true,
                )
            }
            val report = PortableLibraryBackup.restoreArchive(
                store = db.createBackupStore(prefs),
                archiveFile = backupFile,
                mode = RestoreMode.REPLACE,
                restorePreferences = true,
            )
            Log.i(TAG, "STAGE_RESTORE_OK prefsRestored=${report.preferencesRestored} books=${report.booksCreated}")

            val raw = ctx.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE).all
            val summary = raw.entries.sortedBy { it.key }.joinToString("; ") { (k, v) ->
                "$k=${v?.javaClass?.simpleName}($v)"
            }
            Log.i(TAG, "STAGE_RAW_TYPES: $summary")
        } finally {
            db.close()
        }
    }

    /**
     * Verify step for in-place upgrade test: run AFTER `adb install -r` without clearing data.
     * Exercises all public ReaderPreferences getters, ReaderSettingsActivity, and ReaderActivity.
     */
    fun verifyPostUpgradeReadAndUi(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val raw = ctx.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE).all
        val rawSummary = raw.entries.sortedBy { it.key }.joinToString("; ") { (k, v) ->
            "$k=${v?.javaClass?.simpleName}($v)"
        }
        Log.i(TAG, "VERIFY_RAW_TYPES_BEFORE_READ: $rawSummary")

        val prefs = ReaderPreferences(ctx)
        val getterChecks = linkedMapOf<String, () -> Any?>(
            "theme" to { prefs.theme },
            "readerThemeFollowsLibrary" to { prefs.readerThemeFollowsLibrary },
            "readerThemeOverride" to { prefs.readerThemeOverride },
            "readerCustomPaletteEnabled" to { prefs.readerCustomPaletteEnabled },
            "readerCustomBgColor" to { prefs.readerCustomBgColor },
            "readerCustomTextColor" to { prefs.readerCustomTextColor },
            "readerCustomAccentColor" to { prefs.readerCustomAccentColor },
            "readerBackgroundMode" to { prefs.readerBackgroundMode },
            "readerBackgroundDimming" to { prefs.readerBackgroundDimming },
            "fontSizeSp" to { prefs.fontSizeSp },
            "fontWeight" to { prefs.fontWeight },
            "lineSpacingMult" to { prefs.lineSpacingMult },
            "letterSpacingEm" to { prefs.letterSpacingEm },
            "paragraphMarginDp" to { prefs.paragraphMarginDp },
            "textIndentDp" to { prefs.textIndentDp },
            "sideMarginDp" to { prefs.sideMarginDp },
            "speechSpeed" to { prefs.speechSpeed },
            "ttsHighlightColor" to { prefs.ttsHighlightColor },
            "highlightDialogues" to { prefs.highlightDialogues },
            "dialogueBackgroundEnabled" to { prefs.dialogueBackgroundEnabled },
            "dialogueBackgroundColor" to { prefs.dialogueBackgroundColor },
            "dialogueTextColor" to { prefs.dialogueTextColor },
            "dialogueFontWeight" to { prefs.dialogueFontWeight },
            "readingRulerEnabled" to { prefs.readingRulerEnabled },
            "readingRulerLineCount" to { prefs.readingRulerLineCount },
            "readingRulerColor" to { prefs.readingRulerColor },
            "readingRulerOpacityPct" to { prefs.readingRulerOpacityPct },
            "readingRulerPositionFraction" to { prefs.readingRulerPositionFraction },
            "dailyGoalMinutes" to { prefs.dailyGoalMinutes },
            "weeklyGoalMinutes" to { prefs.weeklyGoalMinutes },
            "hideStreaks" to { prefs.hideStreaks },
            "hideGoalNotifications" to { prefs.hideGoalNotifications },
            "readingInactivityTimeoutSec" to { prefs.readingInactivityTimeoutSec },
        )

        val failures = mutableListOf<String>()
        for ((name, fn) in getterChecks) {
            try {
                val value = fn()
                Log.i(TAG, "GETTER_OK $name=$value")
            } catch (t: Throwable) {
                val msg = "GETTER_FAIL $name: ${t.javaClass.name}: ${t.message}"
                Log.e(TAG, msg, t)
                failures.add(msg)
            }
        }

        // Launch ReaderSettingsActivity (public settings path)
        var settingsAct: Activity? = null
        try {
            val intent = Intent(ctx, ReaderSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            settingsAct = instrumentation.startActivitySync(intent)
            SystemClock.sleep(800L)
            Log.i(TAG, "SETTINGS_LAUNCH_OK")
        } catch (t: Throwable) {
            val msg = "SETTINGS_LAUNCH_FAIL: ${t.javaClass.name}: ${t.message}"
            Log.e(TAG, msg, t)
            failures.add(msg)
        } finally {
            settingsAct?.let { act ->
                runCatching { instrumentation.runOnMainSync { act.finish() } }
            }
        }

        // Launch ReaderActivity (public rendering path with ruler + dialogue + custom palette)
        var readerAct: Activity? = null
        try {
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                val bookId = BookDatabase(ctx).use { it.listBooks().firstOrNull()?.id ?: BOOK_ID }
                putExtra("book_id", bookId)
            }
            readerAct = instrumentation.startActivitySync(intent)
            SystemClock.sleep(1500L)
            Log.i(TAG, "READER_LAUNCH_OK")
        } catch (t: Throwable) {
            val msg = "READER_LAUNCH_FAIL: ${t.javaClass.name}: ${t.message}"
            Log.e(TAG, msg, t)
            failures.add(msg)
        } finally {
            readerAct?.let { act ->
                runCatching { instrumentation.runOnMainSync { act.finish() } }
            }
        }

        if (failures.isNotEmpty()) {
            throw AssertionError("C02 upgrade verification found ${failures.size} failure(s):\n${failures.joinToString("\n")}")
        }
    }

    private class SimulatedCrash(msg: String) : RuntimeException(msg)

    private fun ensure(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError(msg)
    }

    /**
     * Self-contained regression: simulates pre-58565088 Float entries in real SharedPreferences,
     * verifies read-repair preserves colors & bounds without ClassCastException, repairs XML types,
     * and opens both ReaderSettingsActivity and ReaderActivity cleanly.
     */
    fun verifiesWrongTypedNumericPrefsSurviveReadRepairAndSettingsRender(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val rawPrefs = ctx.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
        val backupSnapshot = LinkedHashMap<String, Any?>(rawPrefs.all)
        val db = BookDatabase(ctx)
        var importedId: String? = null
        try {
            val epubFile = File(ctx.cacheDir, "c02_self_contained.epub")
            writeSyntheticEpub(epubFile)
            importedId = db.importFromUri(android.net.Uri.fromFile(epubFile), epubFile.name).id

            rawPrefs.edit()
                .putBoolean("highlight_dialogues", true)
                .putBoolean("dialogue_bg_enabled", true)
                .putFloat("dialogue_bg_color", 0xFF334455.toInt().toFloat())
                .putFloat("dialogue_text_color", 0xFF112233.toInt().toFloat())
                .putBoolean("reading_ruler_enabled", true)
                .putFloat("reading_ruler_line_count", 3.0f)
                .putFloat("reading_ruler_color", 0xFF228855.toInt().toFloat())
                .putFloat("reading_ruler_opacity_pct", 35.0f)
                .putInt("reading_ruler_position_fraction", 0)
                .putFloat("reading_goal_daily_min", 45.0f)
                .putFloat("reading_goal_weekly_min", 240.0f)
                .putFloat("reader_custom_bg_color", 0xFFF4ECD8.toInt().toFloat())
                .commit()

            val prefs = ReaderPreferences(ctx)
            ensure(prefs.dialogueBackgroundColor == 0xFF334455.toInt(), "dialogueBackgroundColor mismatch")
            ensure(prefs.dialogueTextColor == 0xFF112233.toInt(), "dialogueTextColor mismatch")
            ensure(prefs.readingRulerLineCount == 3, "readingRulerLineCount mismatch")
            ensure(prefs.readingRulerColor == 0xFF228855.toInt(), "readingRulerColor mismatch")
            ensure(prefs.readingRulerOpacityPct == 35, "readingRulerOpacityPct mismatch")
            ensure(prefs.readingRulerPositionFraction == 0.0f, "readingRulerPositionFraction mismatch")
            ensure(prefs.dailyGoalMinutes == 45, "dailyGoalMinutes mismatch")
            ensure(prefs.weeklyGoalMinutes == 240, "weeklyGoalMinutes mismatch")
            ensure(prefs.readerCustomBgColor == 0xFFF4ECD8.toInt(), "readerCustomBgColor mismatch")

            // Verify underlying types were repaired on disk
            val after = rawPrefs.all
            ensure(after["dialogue_bg_color"] is Int, "dialogue_bg_color not repaired to Int")
            ensure(after["reading_ruler_color"] is Int, "reading_ruler_color not repaired to Int")
            ensure(after["reading_goal_daily_min"] is Int, "reading_goal_daily_min not repaired to Int")
            ensure(after["reading_ruler_position_fraction"] is Float, "reading_ruler_position_fraction not repaired to Float")

            val settingsIntent = Intent(ctx, ReaderSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val settingsAct = instrumentation.startActivitySync(settingsIntent)
            SystemClock.sleep(500L)
            instrumentation.runOnMainSync { settingsAct.finish() }

            val readerIntent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("book_id", importedId)
            }
            val readerAct = instrumentation.startActivitySync(readerIntent)
            SystemClock.sleep(1000L)
            instrumentation.runOnMainSync { readerAct.finish() }
        } finally {
            importedId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            db.close()
            restoreRawPrefs(rawPrefs, backupSnapshot)
        }
    }

    /**
     * Verifies clean v13 restore, already-correct values, missing keys, documented exclusions,
     * and recovery on restart after simulated crash before preferences apply.
     */
    fun verifiesCleanV13RestoreAlreadyCorrectMissingKeysAndRestartRecovery(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val root = File(ctx.cacheDir, "c02_clean_v13_${System.nanoTime()}").apply { mkdirs() }
        val isolatedCtx = object : android.content.ContextWrapper(ctx) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(File(root, "db").apply { mkdirs() }, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                ctx.getSharedPreferences("c02_v13_${root.name}_$name", mode)
        }
        val db = BookDatabase(isolatedCtx)
        val prefs = ReaderPreferences(isolatedCtx)
        try {
            // 1. Missing keys -> defaults
            ensure(prefs.readingRulerColor == 0xFF4F8BFF.toInt(), "default ruler color")
            ensure(prefs.dailyGoalMinutes == 0, "default daily goal")

            // 2. Seed and export clean v13 archive
            prefs.readingRulerEnabled = true
            prefs.readingRulerLineCount = 4
            prefs.readingRulerColor = 0xFF117744.toInt()
            prefs.readingRulerOpacityPct = 40
            prefs.readingRulerPositionFraction = 0.65f
            prefs.dialogueBackgroundColor = 0xFF223344.toInt()
            prefs.dialogueTextColor = 0xFF445566.toInt()
            prefs.dailyGoalMinutes = 50
            prefs.weeklyGoalMinutes = 350

            val epub = File(root, "v13.epub")
            writeSyntheticEpub(epub)
            db.importFromUri(android.net.Uri.fromFile(epub), epub.name)

            val archive = File(root, "v13_backup.zip")
            FileOutputStream(archive).use { fos ->
                PortableLibraryBackup.exportArchive(db.createBackupStore(prefs), fos, includePublications = true)
            }

            // 3. Clean restore into cleared prefs -> verify exact XML types
            val raw = isolatedCtx.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE)
            raw.edit().clear().commit()
            PortableLibraryBackup.restoreArchive(db.createBackupStore(prefs), archive, RestoreMode.REPLACE, restorePreferences = true)
            val afterClean = raw.all
            ensure(afterClean["reading_ruler_color"] is Int && afterClean["reading_ruler_color"] == 0xFF117744.toInt(), "clean restore ruler color")
            ensure(afterClean["reading_ruler_line_count"] is Int && afterClean["reading_ruler_line_count"] == 4, "clean restore ruler lines")
            ensure(afterClean["reading_ruler_opacity_pct"] is Int && afterClean["reading_ruler_opacity_pct"] == 40, "clean restore ruler opacity")
            ensure(afterClean["reading_ruler_position_fraction"] is Float, "clean restore ruler fraction")
            ensure(afterClean["dialogue_bg_color"] is Int && afterClean["dialogue_bg_color"] == 0xFF223344.toInt(), "clean restore dlg bg")
            ensure(afterClean["dialogue_text_color"] is Int && afterClean["dialogue_text_color"] == 0xFF445566.toInt(), "clean restore dlg text")
            ensure(afterClean["reading_goal_daily_min"] is Int && afterClean["reading_goal_daily_min"] == 50, "clean restore daily goal")
            ensure(afterClean["reading_goal_weekly_min"] is Int && afterClean["reading_goal_weekly_min"] == 350, "clean restore weekly goal")
            ensure(prefs.repairLegacyNumericPreferences(synchronous = true) == 0, "already-correct values should need 0 repairs")

            // 4. Recovery on restart: crash after SQLite commit before post-commit prefs apply
            raw.edit().clear().commit()
            val faultStore = SqliteLibraryBackupStore(db, prefs, object : RestoreFaultHook {
                override fun afterSqliteCommitBeforePostCommit() {
                    throw SimulatedCrash("simulated_crash_before_prefs_apply")
                }
            })
            val err = runCatching {
                PortableLibraryBackup.restoreArchive(faultStore, archive, RestoreMode.REPLACE, restorePreferences = true)
            }.exceptionOrNull()
            ensure(err is SimulatedCrash, "expected SimulatedCrash, got $err")
            ensure(!raw.contains("reading_ruler_color"), "prefs should not yet be applied before restart recovery")

            SqliteLibraryBackupStore.recoverPendingRestore(db.writableDatabase, File(isolatedCtx.filesDir, "books"), prefs)
            ensure(prefs.readingRulerColor == 0xFF117744.toInt(), "recovered ruler color")
            ensure(prefs.dailyGoalMinutes == 50, "recovered daily goal")
            ensure(raw.all["reading_ruler_color"] is Int, "recovered ruler color type must be Int")
        } finally {
            db.close()
            ctx.deleteSharedPreferences("c02_v13_${root.name}_holos_reader_prefs")
            root.deleteRecursively()
        }
    }

    /**
     * Verifies legacy portable-archive import (schema v1 without collections/userMetadata/savedViews)
     * and overlapping-generation SQLite restore behavior with real disk publications.
     */
    fun verifiesLegacyPortableArchiveImportAndOverlappingGenerationSqlite(instrumentation: Instrumentation) {
        val ctx = instrumentation.targetContext
        val root = File(ctx.cacheDir, "c02_legacy_gen_${System.nanoTime()}").apply { mkdirs() }
        val isolatedCtx = object : android.content.ContextWrapper(ctx) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = File(File(root, "db").apply { mkdirs() }, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                ctx.getSharedPreferences("c02_leg_${root.name}_$name", mode)
        }
        val db = BookDatabase(isolatedCtx)
        val prefs = ReaderPreferences(isolatedCtx)
        try {
            // Seed existing generation on disk
            val epub1 = File(root, "shared_name.epub")
            writeSyntheticEpub(epub1)
            val existing = db.importFromUri(android.net.Uri.fromFile(epub1), "shared_name.epub")

            // Build a legacy portable archive (schemaVersion=1, no collections/userMetadata/savedViews, older pref map)
            val epubBytes = epub1.readBytes()
            val payloadJson = """{
              "books": [{
                "id": "legacy-book-1",
                "contentSha256": "${existing.contentSha256}",
                "title": "Legacy Imported Title",
                "author": "Legacy Author",
                "fileName": "${existing.fileName}",
                "chapterCount": 1,
                "lastChapterIndex": 0,
                "lastBlockIndex": 1,
                "status": "READING",
                "tags": "",
                "readingTimeSec": 120,
                "addedAtMs": 1700000000000,
                "lastReadAtMs": 1700000005000,
                "spineHrefs": ["OEBPS/ch1.xhtml"]
              }],
              "bookmarks": [],
              "annotations": [],
              "readingActivity": [{"dayKey": "2026-12-01", "seconds": 120, "pages": 2}],
              "preferences": {
                "theme": 2,
                "font_sp": 20.5,
                "reading_ruler_color": -14514091,
                "reading_ruler_line_count": 2,
                "reading_goal_daily_min": 30,
                "bearer_token": "must-be-ignored"
              }
            }""".trimIndent()
            val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            val payloadSha = sha.digest(payloadBytes).joinToString("") { "%02x".format(it) }
            val pubSha = java.security.MessageDigest.getInstance("SHA-256").digest(epubBytes).joinToString("") { "%02x".format(it) }
            val manifestJson = """{
              "schemaVersion": 1,
              "format": "holos-library-backup",
              "createdAt": "2026-01-01T00:00:00Z",
              "appVersion": "5.1.0",
              "includePublications": true,
              "excluded": ["server_credentials_and_tokens"],
              "payloadSha256": "$payloadSha",
              "bookCount": 1,
              "bookmarkCount": 0,
              "annotationCount": 0,
              "activityDayCount": 1,
              "publications": {
                "legacy-book-1": {
                  "entryName": "publications/legacy-book-1.epub",
                  "sha256": "$pubSha",
                  "sizeBytes": ${epubBytes.size}
                }
              }
            }""".trimIndent()

            val legacyZip = File(root, "legacy_v1.zip")
            ZipOutputStream(FileOutputStream(legacyZip)).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifestJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("library.json"))
                zos.write(payloadBytes)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("publications/legacy-book-1.epub"))
                zos.write(epubBytes)
                zos.closeEntry()
            }

            // Overlapping-generation REPLACE restore using the same fileName as existing book
            val report = PortableLibraryBackup.restoreArchive(
                store = db.createBackupStore(prefs),
                archiveFile = legacyZip,
                mode = RestoreMode.REPLACE,
                restorePreferences = true,
            )
            ensure(report.booksCreated == 1, "expected 1 book created, got ${report.booksCreated}")
            val books = db.listBooks()
            ensure(books.size == 1 && books.first().title == "Legacy Imported Title", "unexpected books: $books")
            val bookFile = File(File(isolatedCtx.filesDir, "books"), books.first().fileName)
            ensure(bookFile.exists() && bookFile.length() == epubBytes.size.toLong(), "restored generation file missing")
            ensure(prefs.readingRulerColor == -14514091, "legacy ruler color")
            ensure(prefs.readingRulerLineCount == 2, "legacy ruler lines")
            ensure(prefs.dailyGoalMinutes == 30, "legacy daily goal")
            val raw = isolatedCtx.getSharedPreferences("holos_reader_prefs", Context.MODE_PRIVATE).all
            ensure(!raw.containsKey("bearer_token"), "excluded secret key leaked")
            ensure(raw["reading_ruler_color"] is Int, "legacy ruler color must be Int")
        } finally {
            db.close()
            ctx.deleteSharedPreferences("c02_leg_${root.name}_holos_reader_prefs")
            root.deleteRecursively()
        }
    }

    private fun restoreRawPrefs(prefs: android.content.SharedPreferences, snapshot: Map<String, Any?>) {
        val ed = prefs.edit().clear()
        for ((k, v) in snapshot) {
            when (v) {
                is Boolean -> ed.putBoolean(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Float -> ed.putFloat(k, v)
                is String -> ed.putString(k, v)
            }
        }
        ed.commit()
    }
}
