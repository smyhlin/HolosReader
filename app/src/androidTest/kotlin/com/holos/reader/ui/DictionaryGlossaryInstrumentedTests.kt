package com.holos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.TextView
import com.holos.reader.dictionary.DictionaryLookupMode
import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.dictionary.OptionalServerDictionaryClient
import com.holos.reader.dictionary.OptionalServerLookupConfig
import com.holos.reader.dictionary.ServerDictionaryCache
import com.holos.reader.dictionary.ServerLookupOutcome
import java.util.concurrent.atomic.AtomicBoolean
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.glossary.BookLocation
import com.holos.reader.glossary.GlossaryAliasEvidence
import com.holos.reader.glossary.GlossaryCategory
import com.holos.reader.glossary.GlossaryEntry
import com.holos.reader.glossary.GlossaryFact
import com.holos.reader.glossary.GlossaryMetadataClaimKind
import com.holos.reader.glossary.GlossaryMetadataEvidence
import com.holos.reader.glossary.GlossarySpoilerFilter
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.glossary.SafeXRayEngine
import com.holos.reader.glossary.XRayBlockText
import com.holos.reader.glossary.XRayCutoff
import com.holos.reader.glossary.XRayScope
import com.holos.reader.test.SharedPrefsSnapshot
import com.holos.reader.tts.HolosEngineHolder
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReaderTheme
import com.holos.reader.tts.internalPreviewAudio
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation tests for Offline Dictionary & Vocabulary (#194) and
 * Spoiler-Aware Per-Edition Glossary (#198).
 */
object DictionaryGlossaryInstrumentedTests {

    fun offlineDictionaryLookupAlternativesSaveReviewAndPreservePosition(inst: Instrumentation) {
        val ctx = inst.targetContext
        val db = BookDatabase(ctx)
        val prefs = ReaderPreferences(ctx)
        prefs.dictionarySourceLang = "auto"
        prefs.dictionaryTargetLang = "en"
        prefs.dictionaryPreferBilingual = true
        prefs.dictionaryServerLookupEnabled = false

        val epubFile = createSyntheticUkrainianEpub(ctx, "c09_dict_e2e.epub")
        val book = epubFile.inputStream().use { db.importAcquiredEpub(it, epubFile.name) }
        try {
            // Verify bundled CC0 bilingual fixtures & missing-pack offline behavior directly
            val engine = LocalDictionaryEngine.loadDefault(ctx)
            val missing = engine.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "de"))
            check(missing.status == DictionaryLookupStatus.MISSING_DICTIONARY) {
                "Expected MISSING_DICTIONARY for uk->de, got ${missing.status}"
            }
            check(missing.missingPackMessage?.contains("UK → DE") == true) {
                "Missing pack message not readable: ${missing.missingPackMessage}"
            }

            // Launch ReaderActivity at Chapter 1 (index 1), Block 2
            db.updateProgress(book.id, 1, 2, addSeconds = 0, reachedEnd = false)
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            }
            val activity = inst.startActivitySync(intent) as ReaderActivity
            try {
                waitUntil(10_000L) { activity.isChapterCommittedForTest(1) }
                val posBefore = onUi(inst) { activity.getCurrentReadingPositionForTest() }
                check(posBefore.first == 1) { "Expected chapter 1 before lookup, got $posBefore" }

                // 1. Open offline dictionary lookup for ambiguous word "замок"
                val dictDialog = onUi(inst) { activity.openDictionaryForTest("замок", blockPosition = 2) }
                    ?: error("Dictionary dialog did not open")
                val headwordBefore = onUi(inst) { findViewByTag(dictDialog, "dict_headword")?.let { (it as TextView).text.toString() } }
                val alt1 = onUi(inst) { findViewByTag(dictDialog, "dict_alt_chip_1") }
                check(alt1 != null) { "Expected second alternative chip for ambiguous word 'замок'" }

                // 2. Switch to alternative sense (lock) and save to vocabulary
                onUi(inst) {
                    alt1.performClick()
                    findViewByTag(dictDialog, "dict_save_vocab_btn")?.performClick()
                }
                val headwordAfter = onUi(inst) { findViewByTag(dictDialog, "dict_headword")?.let { (it as TextView).text.toString() } }
                check(headwordAfter != headwordBefore) {
                    "Expected switching alternative chip to change sense ($headwordBefore -> $headwordAfter)"
                }
                onUi(inst) { dictDialog.dismiss() }

                // 3. Verify saved vocabulary in SQLite and review it via VocabularyReviewDialog
                val saved = db.listVocabularyForBook(book.id)
                check(saved.size == 1 && saved.first().lemma == "замок") {
                    "Expected 1 saved vocabulary entry for 'замок', got $saved"
                }
                val vocabId = saved.first().id
                val vocabDialog = onUi(inst) { activity.openVocabularyForTest() }
                    ?: error("Vocabulary dialog did not open")
                onUi(inst) {
                    findViewByTag(vocabDialog, "vocab_review_btn_$vocabId")?.performClick()
                    vocabDialog.dismiss()
                }
                val afterReview = db.listVocabularyForBook(book.id).first()
                check(afterReview.reviewCount == 1 && afterReview.mastered) {
                    "Expected reviewed+mastered vocabulary entry, got $afterReview"
                }

                // 4. Verify reading position is preserved identically after lookup & review
                val posAfter = onUi(inst) { activity.getCurrentReadingPositionForTest() }
                check(posAfter == posBefore) {
                    "Reading position changed across dictionary/vocab flow: before=$posBefore after=$posAfter"
                }
            } finally {
                onUi(inst) { activity.finish() }
                inst.waitForIdleSync()
            }
        } finally {
            db.deleteBooks(listOf(book.id))
            epubFile.delete()
        }
    }

    fun cachedServerLookupBindsCurrentSurfaceAndKeepsOfflineOnMiss(inst: Instrumentation) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val oldSource = prefs.dictionarySourceLang
        val oldTarget = prefs.dictionaryTargetLang
        val oldEnabled = prefs.dictionaryServerLookupEnabled
        val oldOrigin = prefs.dictionaryServerOrigin
        val oldToken = prefs.dictionaryServerToken
        val oldExternal = prefs.dictionaryServerAllowExternal
        val slowPostArrived = CountDownLatch(1)
        val releaseSlowPost = CountDownLatch(1)
        val posts = CopyOnWriteArrayList<String>()
        val caps = """{"dictionary":{"sourceId":"dict-ci","sourceVersion":"1","modes":["lookup"],
            "languagePairs":[{"source":"uk","target":"en","modes":["lookup"]}]}}"""
        val hit = """{"status":"found","entries":[{"headword":"замок","lemma":"замок","stressed":"за́мок",
            "translation":"castle; fortress","definition":"Fixture fortress definition."}]}"""
        val miss = """{"status":"not_found","entries":[]}"""
        val epub = createSyntheticUkrainianEpub(ctx, "dictionary_cached_surface_ci.epub", "dictionary-cached-surface")
        try {
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val serverThread = Thread {
                    while (true) {
                        val socket = try {
                            server.accept()
                        } catch (_: java.io.IOException) {
                            break
                        }
                        socket.use exchange@{
                            socket.soTimeout = 5_000
                            // ISO-8859-1 keeps the HTTP byte count exact while reading headers and body.
                            val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                            val request = input.readLine() ?: return@exchange
                            var length = 0
                            while (true) {
                                val header = input.readLine() ?: return@exchange
                                if (header.isEmpty()) break
                                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                    length = header.substringAfter(':').trim().toInt()
                                }
                            }
                            val response = if (request.startsWith("POST ")) {
                                val data = CharArray(length)
                                var from = 0
                                while (from < length) {
                                    val count = input.read(data, from, length - from)
                                    if (count == -1) return@exchange
                                    from += count
                                }
                                val json = org.json.JSONObject(String(data).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8))
                                val text = json.getString("text")
                                check(json.getString("source_lang") == "uk" && json.getString("target_lang") == "en")
                                check(!json.has("approved_context"))
                                posts.add(text)
                                when (text) {
                                    "за́мок", "За́мок" -> hit
                                    "запізнілий" -> {
                                        slowPostArrived.countDown()
                                        releaseSlowPost.await(5, TimeUnit.SECONDS)
                                        hit
                                    }
                                    else -> miss
                                }
                            } else {
                                caps
                            }
                            val body = response.toByteArray(Charsets.UTF_8)
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            runCatching {
                                socket.getOutputStream().apply {
                                    write(header.toByteArray(Charsets.US_ASCII))
                                    write(body)
                                    flush()
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                try {
                    prefs.dictionarySourceLang = "auto"
                    prefs.dictionaryTargetLang = "en"
                    prefs.dictionaryServerLookupEnabled = true
                    prefs.dictionaryServerOrigin = "http://127.0.0.1:${server.localPort}"
                    prefs.dictionaryServerToken = ""
                    prefs.dictionaryServerAllowExternal = false
                    BookDatabase(ctx).use { db ->
                        val book = epub.inputStream().use { db.importAcquiredEpub(it, epub.name) }
                        try {
                            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                            }
                            val activity = inst.startActivitySync(intent) as ReaderActivity
                            try {
                                waitUntil(10_000) { activity.isChapterCommittedForTest(0) }
                                fun textVisible(text: String): Boolean =
                                    inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty().isNotEmpty()
                                fun clickDialogText(text: String) = clickDialogItem(inst, text)
                                fun open(word: String): AlertDialog = checkNotNull(onUi(inst) { activity.openDictionaryForTest(word) })
                                fun click(dialog: AlertDialog, tag: String) = onUi(inst) {
                                    val button = checkNotNull(findViewByTag(dialog, tag))
                                    check(button.isEnabled && button.performClick()) { "Cannot click $tag" }
                                }
                                fun edit(dialog: AlertDialog, text: String) = onUi(inst) {
                                    (findViewByTag(dialog, "dict_query_input") as EditText).setText(text)
                                }
                                fun value(dialog: AlertDialog, tag: String): String = onUi(inst) {
                                    (findViewByTag(dialog, tag) as TextView).text.toString()
                                }
                                fun sendServerLookup(dialog: AlertDialog) {
                                    val previousPosts = posts.toList()
                                    click(dialog, "dict_server_lookup_btn")
                                    clickDialogText(AppStrings.t(activity, "Авто (UK) → EN", "Auto (UK) → EN"))
                                    waitUntil(5_000) { textVisible("Direction: uk → en") }
                                    check(posts == previousPosts) { "Selected text was sent before disclosure approval" }
                                    clickDialogText(AppStrings.t(activity, "Надіслати", "Send"))
                                }

                                val found = open("за́мок")
                                sendServerLookup(found)
                                waitUntil(5_000) { "Fixture fortress definition." == value(found, "dict_definition") }
                                edit(found, "За́мок")
                                onUi(inst) {
                                    check(findViewByTag(found, "dict_save_vocab_btn")?.isEnabled == false)
                                    check(findViewByTag(found, "dict_add_glossary_btn")?.isEnabled == false)
                                }
                                sendServerLookup(found)
                                val cached = AppStrings.t(activity, "кеш", "cached")
                                waitUntil(5_000) { "($cached)" in value(found, "dict_direction_label") }
                                check(posts == listOf("за́мок")) { "Capitalization did not reuse the lookup" }
                                click(found, "dict_save_vocab_btn")
                                val saved = db.listVocabularyForBook(book.id).single()
                                check(saved.surfaceForm == "За́мок" && saved.translation == "castle; fortress")
                                click(found, "dict_add_glossary_btn")
                                waitUntil(5_000) {
                                    val root = inst.uiAutomation.rootInActiveWindow
                                    val name = root?.findAccessibilityNodeInfosByText("За́мок")
                                        .orEmpty().any { it.isEditable && it.text?.toString() == "За́мок" }
                                    val definition = root?.findAccessibilityNodeInfosByText("Fixture fortress definition.")
                                        .orEmpty().any { it.isEditable && it.text?.toString() == "Fixture fortress definition." }
                                    name && definition
                                }
                                clickDialogText(AppStrings.t(activity, "Скасувати", "Cancel"))

                                val offline = open("книжка")
                                val localTranslation = value(offline, "dict_translation")
                                check("book" in localTranslation)
                                val offlineBadge = AppStrings.t(activity, "Офлайн · на сервері не знайдено", "Offline · no server match")
                                sendServerLookup(offline)
                                waitUntil(5_000) { offlineBadge in value(offline, "dict_direction_label") }
                                check(value(offline, "dict_translation") == localTranslation)
                                edit(offline, "«книжка»")
                                click(offline, "dict_lookup_btn")
                                sendServerLookup(offline)
                                waitUntil(5_000) { offlineBadge in value(offline, "dict_direction_label") }
                                check(value(offline, "dict_translation") == localTranslation)
                                check(posts == listOf("за́мок", "книжка")) { "Punctuation did not reuse the miss" }

                                edit(offline, "запізнілий")
                                sendServerLookup(offline)
                                check(slowPostArrived.await(5, TimeUnit.SECONDS))
                                edit(offline, "книжка")
                                click(offline, "dict_lookup_btn")
                                // A new discovery runs behind the delayed POST and its queued callback.
                                click(offline, "dict_server_lookup_btn")
                                releaseSlowPost.countDown()
                                val auto = AppStrings.t(activity, "Авто (UK) → EN", "Auto (UK) → EN")
                                waitUntil(5_000) { textVisible(auto) }
                                check(value(offline, "dict_translation") == localTranslation) { "Stale server result overwrote the new selection" }
                                clickDialogText(AppStrings.t(activity, "Скасувати", "Cancel"))
                                onUi(inst) { offline.dismiss() }
                            } finally {
                                onUi(inst) { activity.finish() }
                                inst.waitForIdleSync()
                            }
                        } finally {
                            db.deleteBooks(listOf(book.id))
                        }
                    }
                } finally {
                    releaseSlowPost.countDown()
                    server.close()
                    serverThread.join(1_000)
                }
            }
        } finally {
            prefs.dictionarySourceLang = oldSource
            prefs.dictionaryTargetLang = oldTarget
            prefs.dictionaryServerLookupEnabled = oldEnabled
            prefs.dictionaryServerOrigin = oldOrigin
            prefs.dictionaryServerToken = oldToken
            prefs.dictionaryServerAllowExternal = oldExternal
            epub.delete()
        }
    }

    fun sameLanguageDictionaryMissSavesActualFallbackLanguage(inst: Instrumentation) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val oldSource = prefs.dictionarySourceLang
        val oldTarget = prefs.dictionaryTargetLang
        val oldServerLookup = prefs.dictionaryServerLookupEnabled
        val pack = File.createTempFile("uk-uk-ci-", ".hdict", LocalDictionaryEngine.userDictionariesDir(ctx))
        val epub = createSyntheticUkrainianEpub(ctx, "dictionary_fallback_${pack.nameWithoutExtension}.epub")
        try {
            pack.writeText(
                "# name: Ukrainian fixture\n# source_lang: uk\n# target_lang: uk\n" +
                    "ліс\tліс\tіменник\tГусте скупчення дерев.\t\t\n",
            )
            prefs.dictionarySourceLang = "uk"
            prefs.dictionaryTargetLang = "uk"
            prefs.dictionaryServerLookupEnabled = false
            BookDatabase(ctx).use { db ->
                val book = epub.inputStream().use { db.importAcquiredEpub(it, epub.name) }
                try {
                    val intent = Intent(ctx, ReaderActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                    }
                    val activity = inst.startActivitySync(intent) as ReaderActivity
                    try {
                        waitUntil(10_000L) { activity.isChapterCommittedForTest(0) }
                        val dictionary = onUi(inst) { activity.openDictionaryForTest("книжка") }
                            ?: error("Could not open offline lookup")
                        try {
                            val translation = onUi(inst) {
                                (findViewByTag(dictionary, "dict_translation") as TextView).text.toString()
                            }
                            check("(EN)" in translation && "book" in translation) {
                                "Expected the bundled English translation to be labelled EN: $translation"
                            }
                            onUi(inst) {
                                check(findViewByTag(dictionary, "dict_save_vocab_btn")?.performClick() == true)
                            }
                        } finally {
                            onUi(inst) { dictionary.dismiss() }
                        }
                        val saved = db.listVocabularyForBook(book.id).single()
                        check(saved.lemma == "книжка" && saved.sourceLang == "uk" && saved.targetLang == "en") {
                            "Vocabulary must keep the fallback entry language rather than the requested UK→UK direction"
                        }
                    } finally {
                        onUi(inst) { activity.finish() }
                        inst.waitForIdleSync()
                    }
                } finally {
                    db.deleteBooks(listOf(book.id))
                }
            }
        } finally {
            prefs.dictionarySourceLang = oldSource
            prefs.dictionaryTargetLang = oldTarget
            prefs.dictionaryServerLookupEnabled = oldServerLookup
            pack.delete()
            epub.delete()
        }
    }

    fun glossaryEntryValidationPreservesDraft(inst: Instrumentation) {
        withDictionaryHost(inst) { activity, db, prefs ->
            val location = BookLocation(2, 5, 3, 12)
            val citation = """{"spineIndex":2,"blockIndex":5,"startOffset":3,"endOffset":12}"""
            val fact = "Марта лагодила годинник. ".repeat(30).trim()
            for (language in listOf(AppStrings.LANG_EN, AppStrings.LANG_UK)) {
                prefs.appLanguage = language
                val errorMessage = if (language == AppStrings.LANG_EN) "Enter a name or term" else "Введіть ім’я або термін"
                val book = BookRecord("entry-$language", "entry.epub", "Entry", "Author")
                val edition = GlossaryStore.editionKeyFor(book.id, book.contentSha256)
                var saves = 0
                fun openForm(): View {
                    onUi(inst) {
                        GlossaryDialog.showCreateEntryDialog(activity, db, prefs, book, "", "", location, citation) { saves++ }
                    }
                    inst.waitForIdleSync()
                    return onUi(inst) {
                        WindowInspector.getGlobalWindowViews().single { it.findViewWithTag<View>("glossary_entry_name") != null }
                    }
                }
                fun View.field(key: String) = checkNotNull(findViewWithTag<EditText>("glossary_entry_$key"))
                fun View.click(id: Int) = onUi(inst) { check(checkNotNull(findViewById<View>(id)).performClick()) }

                val cancelled = openForm()
                onUi(inst) { cancelled.field("fact").setText("Discard me") }
                cancelled.click(android.R.id.button2)
                inst.waitForIdleSync()
                check(!onUi(inst) { cancelled.isAttachedToWindow })
                check(db.listGlossaryEntries(book.id, edition).isEmpty() && saves == 0)

                val form = openForm()
                onUi(inst) {
                    check(form.field("fact").text.isEmpty())
                    form.field("fact").setText(fact)
                    form.field("aliases").setText("Тінь, Сова")
                    form.field("disambiguator").setText("старша")
                }
                for (invalid in listOf("", " \t\u00a0 ")) {
                    onUi(inst) {
                        form.field("name").setText(invalid)
                        form.field("fact").requestFocus()
                    }
                    form.click(android.R.id.button1)
                    inst.waitForIdleSync()
                    onUi(inst) {
                        check(form.isAttachedToWindow && saves == 0)
                        val name = form.field("name")
                        check(name.isFocused && name.error?.toString() == errorMessage)
                        check(name.text.toString() == invalid)
                        check(form.field("aliases").text.toString() == "Тінь, Сова")
                        check(form.field("disambiguator").text.toString() == "старша")
                        check(form.field("fact").text.toString() == fact)
                    }
                    check(db.listGlossaryEntries(book.id, edition).isEmpty())
                }

                onUi(inst) { form.field("name").setText(" Марта ") }
                // Failed child writes must roll the entry back and allow retrying the same form.
                db.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_fact BEFORE INSERT ON glossary_facts BEGIN SELECT RAISE(ABORT, 'test'); END"
                )
                form.click(android.R.id.button1)
                inst.waitForIdleSync()
                check(onUi(inst) { form.isAttachedToWindow && saves == 0 })
                check(db.listGlossaryEntries(book.id, edition).isEmpty())
                db.writableDatabase.execSQL("DROP TRIGGER fail_fact")
                form.click(android.R.id.button1)
                inst.waitForIdleSync()
                check(onUi(inst) { !form.isAttachedToWindow && saves == 1 })
                val entry = db.listGlossaryEntries(book.id, edition).single()
                check(entry.canonicalName == "Марта" && entry.firstLocation == location && entry.firstLocatorJson == citation)
                val savedFact = db.listGlossaryFacts(book.id, edition).getValue(entry.id).single()
                check(savedFact.factText == fact && savedFact.location == location && savedFact.locatorJson == citation)
                val aliases = db.listGlossaryAliasEvidence(book.id, edition).getValue(entry.id)
                check(aliases.map { it.aliasText } == listOf("Тінь", "Сова"))
                check(aliases.all { it.evidenceLocation == location && it.evidenceLocatorJson == citation })
                val detail = db.listGlossaryMetadataEvidence(book.id, edition).getValue(entry.id).single()
                check(detail.claimKind == GlossaryMetadataClaimKind.DISAMBIGUATOR && detail.claimValue == "старша")
                check(detail.evidenceLocation == location && detail.evidenceLocatorJson == citation)
            }
        }
    }

    fun stressPreviewKeepsSavedRules(inst: Instrumentation) {
        val ctx = inst.targetContext
        val prefs = ReaderPreferences(ctx)
        val originalPrefs = SharedPrefsSnapshot.capture(ctx, "holos_reader_prefs")
        val file = HolosEngineHolder.getUserStressFile(ctx)
        val originalBytes = if (file.exists()) file.readBytes() else null
        val rules = HolosEngineHolder.getUserOverrides(ctx)
        val originalText = rules.getRawText()
        val couldAutoPlay = internalPreviewAudio.automaticPlaybackAllowed
        fun withEditor(block: (View) -> Unit) {
            val editor = inst.startActivitySync(Intent(ctx, StressEditorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                val root = onUi(inst) { editor.window.decorView }
                onUi(inst) {
                    val save = checkNotNull(root.findViewWithTag<TextView>("stress_save"))
                    val fill = checkNotNull((save.background as GradientDrawable).color).defaultColor
                    val foreground = Color.luminance(save.currentTextColor)
                    val background = Color.luminance(fill)
                    check((maxOf(foreground, background) + 0.05f) / (minOf(foreground, background) + 0.05f) >= 4.5f)
                }
                block(root)
            } finally {
                onUi(inst) { editor.finish() }
                inst.waitForIdleSync()
            }
        }
        fun View.field(tag: String) = checkNotNull(findViewWithTag<EditText>(tag))
        fun View.press(tag: String) = check(checkNotNull(findViewWithTag<View>(tag)).performClick())
        try {
            prefs.theme = ReaderTheme.NORD
            prefs.appLanguage = AppStrings.LANG_EN
            val saved = "# original\nза+мок\n"
            val draft = "замо+к"
            HolosEngineHolder.saveUserOverrides(ctx, saved)
            val narration = HolosEngineHolder.getStressifier(ctx)
            val savedSnapshot = rules.snapshot
            fun checkUnchanged() {
                check(file.readText() == saved && rules.snapshot === savedSnapshot)
                check(narration.stressify("замок") == "за́мок")
            }
            withEditor { root ->
                onUi(inst) {
                    root.field("stress_rules").setText("")
                    root.field("stress_sample").setText("  ")
                    root.press("stress_test")
                }
                checkUnchanged()
                onUi(inst) {
                    root.field("stress_rules").setText(draft)
                    root.field("stress_sample").setText("замок")
                    root.press("stress_test")
                    root.field("stress_rules").setText("замок=двері+")
                }
                waitUntil(10_000) {
                    onUi(inst) { "замо́к" in checkNotNull(root.findViewWithTag<TextView>("stress_preview")).text }
                }
                checkUnchanged()
                onUi(inst) {
                    root.press("stress_test")
                    root.field("stress_sample").setText("")
                    root.press("stress_test")
                }
            }
            checkUnchanged()
            prefs.theme = ReaderTheme.LIGHT
            prefs.appLanguage = AppStrings.LANG_UK
            withEditor { root ->
                onUi(inst) {
                    check(root.field("stress_rules").text.toString() == saved)
                    root.field("stress_rules").setText(draft)
                    root.press("stress_save")
                }
            }
            check(narration.stressify("замок") == "замо́к")
            check(UserStressOverrides().apply { loadFromFile(file) }.getRawText() == draft)
            withEditor { root -> onUi(inst) { check(root.field("stress_rules").text.toString() == draft) } }
        } finally {
            if (couldAutoPlay) internalPreviewAudio.bookPlaybackRequested()
            rules.loadFromText(originalText)
            if (originalBytes == null) file.delete() else file.writeBytes(originalBytes)
            originalPrefs.restore()
        }
    }

    fun spoilerAwareGlossaryDualAliasEditionsAndRollback(inst: Instrumentation) {
        val ctx = inst.targetContext
        val db = BookDatabase(ctx)
        val epubA = createSyntheticUkrainianEpub(ctx, "c09_glossary_edA.epub", extraMarker = "Edition-A")
        val epubB = createSyntheticUkrainianEpub(ctx, "c09_glossary_edB.epub", extraMarker = "Edition-B")
        val bookA = epubA.inputStream().use { db.importAcquiredEpub(it, epubA.name) }
        val bookB = epubB.inputStream().use { db.importAcquiredEpub(it, epubB.name) }
        try {
            val edKeyA = GlossaryStore.editionKeyFor(bookA.id, bookA.contentSha256)
            val edKeyB = GlossaryStore.editionKeyFor(bookB.id, bookB.contentSha256)
            check(edKeyA != edKeyB) { "Expected distinct per-edition keys for two editions" }

            // Two characters sharing the same canonical name and alias "Тінь" in Edition A,
            // with evidence-anchored disambiguators and alias links established in Ch. 1.
            val id1 = db.addGlossaryEntryAtomic(
                entry = GlossaryEntry(
                    bookId = bookA.id,
                    editionKey = edKeyA,
                    canonicalName = "Олександр",
                    disambiguator = "старший",
                    category = GlossaryCategory.CHARACTER,
                    aliases = listOf("Тінь"),
                    firstLocation = BookLocation(0, 0, 0, 10),
                ),
                initialFact = GlossaryFact(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, factText = "Літописець вежі.", location = BookLocation(0, 0, 0, 10)),
                aliasEvidences = listOf(GlossaryAliasEvidence(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, aliasText = "Тінь", evidenceLocation = BookLocation(0, 0, 0, 10))),
                metadataEvidences = listOf(GlossaryMetadataEvidence(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, claimKind = GlossaryMetadataClaimKind.DISAMBIGUATOR, claimValue = "старший", evidenceLocation = BookLocation(0, 0, 0, 10))),
            )
            val id2 = db.addGlossaryEntryAtomic(
                entry = GlossaryEntry(
                    bookId = bookA.id,
                    editionKey = edKeyA,
                    canonicalName = "Олександр",
                    disambiguator = "шпигун",
                    category = GlossaryCategory.CHARACTER,
                    aliases = listOf("Тінь"),
                    firstLocation = BookLocation(0, 1, 0, 10),
                ),
                initialFact = GlossaryFact(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, factText = "Прибув до брами.", location = BookLocation(0, 1, 0, 10)),
                aliasEvidences = listOf(GlossaryAliasEvidence(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, aliasText = "Тінь", evidenceLocation = BookLocation(0, 1, 0, 10))),
                metadataEvidences = listOf(GlossaryMetadataEvidence(entryId = 0L, bookId = bookA.id, editionKey = edKeyA, claimKind = GlossaryMetadataClaimKind.DISAMBIGUATOR, claimValue = "шпигун", evidenceLocation = BookLocation(0, 1, 0, 10))),
            )
            db.addGlossaryFact(GlossaryFact(entryId = id2, bookId = bookA.id, editionKey = edKeyA, factText = "СПОЙЛЕР: зрадив фортецю у розділі 3.", location = BookLocation(2, 1, 0, 20)))

            // Edition B must remain isolated (zero leaked entries from Edition A)
            check(db.listGlossaryEntries(bookB.id, edKeyB).isEmpty()) {
                "Edition B leaked glossary entries from Edition A"
            }

            // Open ReaderActivity at Chapter 1 (index 1, after both Ch. 1 entries) and search inflected alias "Тінню"
            db.updateProgress(bookA.id, 1, 0, addSeconds = 0, reachedEnd = false)
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, bookA.id)
            }
            val activity = inst.startActivitySync(intent) as ReaderActivity
            try {
                waitUntil(10_000L) { activity.isChapterCommittedForTest(1) }
                val glossaryDialog = onUi(inst) { activity.openGlossaryForTest(query = "Тінню") }
                    ?: error("Glossary dialog did not open")

                waitUntil(5_000L) {
                    onUi(inst) { findViewByTag(glossaryDialog, "glossary_card_entry:$id2") != null }
                }

                // Verify both disambiguated characters appear and future spoiler is NOT shown in default list
                val textBefore = onUi(inst) { collectAllText(glossaryDialog) }
                check("старший" in textBefore && "шпигун" in textBefore) {
                    "Expected both disambiguated characters for alias 'Тінь': $textBefore"
                }
                check("СПОЙЛЕР" !in textBefore) {
                    "Future spoiler leaked before explicit reveal: $textBefore"
                }
                onUi(inst) { glossaryDialog.dismiss() }

                // Progress rollback check: at Ch. 2 (index 2) spoiler is visible; rolling back to Ch. 0 hides it again
                val entriesA = db.listGlossaryEntries(bookA.id, edKeyA)
                val factsA = db.listGlossaryFacts(bookA.id, edKeyA)
                val atCh3 = GlossarySpoilerFilter.matchSelection(entriesA, factsA, "Тінню", BookLocation(2, 2))
                check(atCh3.first { it.entry.id == id2 }.hiddenFutureCount == 0) { "Expected 0 hidden spoilers at Ch. 3" }
                val rolledBack = GlossarySpoilerFilter.matchSelection(entriesA, factsA, "Тінню", BookLocation(0, 1))
                check(rolledBack.first { it.entry.id == id2 }.hiddenFutureCount == 1) {
                    "Expected progress rollback to re-hide Ch. 3 spoiler"
                }
            } finally {
                onUi(inst) { activity.finish() }
                inst.waitForIdleSync()
            }
        } finally {
            db.deleteBooks(listOf(bookA.id, bookB.id))
            epubA.delete()
            epubB.delete()
        }
    }

    fun spoilerlessXRayMigrationIdempotencyAndOfflineCheck(inst: Instrumentation) {
        val base = inst.targetContext
        val root = File(base.cacheDir, "xray-v15-${UUID.randomUUID()}").apply { mkdirs() }
        val ctx = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
        }
        try {
            SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath("holos_reader.db"), null).use { v15 ->
                v15.setForeignKeyConstraintsEnabled(true)
                createV15LibrarySchema(v15)
                v15.execSQL(
                    """
                    INSERT INTO books (id, file_name, title, author, language, chapter_count, added_at)
                    VALUES ('b1', 'legacy.epub', 'Марта', '', 'uk', 3, 1000)
                    """
                )
                v15.execSQL(
                    """
                    INSERT INTO bookmarks (id, book_id, chapter_idx, block_idx, excerpt, created_at, sync_id, sync_revision)
                    VALUES (7, 'b1', 0, 0, 'Лагодила годинник.', 1000, 'bookmark-legacy', 3)
                    """
                )
                v15.execSQL(
                    """
                    INSERT INTO glossary_entries
                    (id, book_id, edition_key, canonical_name, disambiguator, category, aliases_json, first_spine_index, first_block_index, created_at, updated_at)
                    VALUES (42, 'b1', 'ed1', 'Марта', 'таємний агент', 'CHARACTER', '["Сова"]', 0, 0, 1000, 1000)
                    """
                )
                v15.execSQL(
                    """
                    INSERT INTO glossary_facts
                    (id, entry_id, book_id, edition_key, fact_text, spine_index, block_index, created_at)
                    VALUES (99, 42, 'b1', 'ed1', 'Лагодила годинник.', 0, 0, 1000)
                    """
                )
                v15.version = 15
            }

            // Opening the v15 file runs the real SQLiteOpenHelper upgrade to the current version.
            BookDatabase(ctx).use { helper ->
                val db = helper.writableDatabase
                db.rawQuery("SELECT sync_id, sync_revision, sync_owner_scope FROM bookmarks WHERE id = 7", null).use { row ->
                    check(row.moveToFirst() && row.getString(0) == "bookmark-legacy" && row.getLong(1) == 3L && row.isNull(2)) {
                        "Upgrade must retain the v15 bookmark without assigning an unverified owner"
                    }
                }

                // Verify the original glossary rows and conservative projection after migration.
                val entries = GlossaryStore.listEntriesForEdition(db, "b1", "ed1")
                val facts = GlossaryStore.listFactsForEdition(db, "b1", "ed1")
                check(entries.size == 1 && entries[0].id == 42L) { "Legacy entry lost upgrading from v15" }
                check(facts[42L]?.single()?.id == 99L) { "Legacy fact lost upgrading from v15" }

                val safe = SafeXRayEngine.project(
                    entries = entries,
                    factsByEntryId = facts,
                    aliasEvidenceByEntryId = GlossaryStore.listAliasEvidenceForEdition(db, "b1", "ed1"),
                    metadataEvidenceByEntryId = GlossaryStore.listMetadataEvidenceForEdition(db, "b1", "ed1"),
                    mentions = emptyList(),
                    cutoff = XRayCutoff.blockStart(1, 0),
                    scope = XRayScope.BOOK_SO_FAR,
                    query = "",
                    isUkrainian = true,
                )
                check(safe.cards.size == 1) { "Expected migrated entry in safe projection" }
                check(safe.cards[0].safeDisambiguator.isEmpty()) { "Legacy unanchored disambiguator leaked!" }
                check(safe.cards[0].establishedAliases.isEmpty()) { "Legacy unanchored alias leaked!" }

                // Verify idempotent alias linking & unlinking.
                val ev = GlossaryAliasEvidence(
                    entryId = 42L,
                    bookId = "b1",
                    editionKey = "ed1",
                    aliasText = "Сова",
                    evidenceLocation = BookLocation(2, 0, 20, 45),
                )
                GlossaryStore.linkAliasEvidence(db, ev)
                GlossaryStore.linkAliasEvidence(db, ev) // duplicate repeat must not double count!
                val links = GlossaryStore.listAliasEvidenceForEdition(db, "b1", "ed1")[42L].orEmpty()
                check(links.size == 1) { "Duplicate alias link doubled count: ${links.size}" }
                GlossaryStore.deleteAliasEvidence(db, links[0].id)
                check(GlossaryStore.listAliasEvidenceForEdition(db, "b1", "ed1")[42L].isNullOrEmpty()) {
                    "Unlinking alias did not remove row"
                }
                // Verify unlinked alias does NOT reappear under "Legacy aliases" on reveal!
                val refreshedEntry = GlossaryStore.listEntriesForEdition(db, "b1", "ed1").single()
                val revealedAfterUnlink = SafeXRayEngine.queryRevealedDetails(
                    entry = refreshedEntry,
                    facts = GlossaryStore.listFactsForEdition(db, "b1", "ed1")[42L].orEmpty(),
                    aliasEvidences = emptyList(),
                    metadataEvidences = emptyList(),
                    cutoff = XRayCutoff.blockStart(1, 0),
                )
                check("Сова" !in revealedAfterUnlink.legacyAliases) {
                    "Unlinked alias reappeared under legacyAliases: ${revealedAfterUnlink.legacyAliases}"
                }

                // Verify canceled + retried chapter indexing has zero duplicate mentions.
                val chBlocks = listOf(XRayBlockText(0, 0, "Марта лагодила годинник біля мосту."))
                val canceledOk = GlossaryStore.indexChapterMentions(db, "b1", "ed1", 4, 0, chBlocks, isCancelled = { true })
                check(!canceledOk) { "Canceled chapter indexing should return false" }
                check(!GlossaryStore.isChapterIndexed(db, "b1", "ed1", 4, 0)) { "Canceled chapter marked indexed" }

                val indexedOk = GlossaryStore.indexChapterMentions(db, "b1", "ed1", 4, 0, chBlocks)
                check(indexedOk) { "Retry after cancellation should succeed" }
                val count1 = GlossaryStore.listMentionsUpToSpine(db, "b1", "ed1", 4, 0).size
                GlossaryStore.indexChapterMentions(db, "b1", "ed1", 4, 0, chBlocks)
                val count2 = GlossaryStore.listMentionsUpToSpine(db, "b1", "ed1", 4, 0).size
                check(count1 == count2 && count1 > 0) { "Re-indexing chapter duplicated mentions ($count1 vs $count2)" }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun createV15LibrarySchema(db: SQLiteDatabase) {
        // Snapshot of BookDatabase.onCreate and its stores at 1f961a7a23082d662874a3b0002d0f5ee7bfd576
        // (the last revision before the v16 X-Ray migration). Do not use current createTables here.
        """
            CREATE TABLE books (
                id TEXT PRIMARY KEY, file_name TEXT NOT NULL, title TEXT NOT NULL, author TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '', language TEXT NOT NULL, cover_file TEXT,
                chapter_count INTEGER NOT NULL, last_chapter INTEGER NOT NULL DEFAULT 0,
                last_block INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'UNREAD',
                tags TEXT NOT NULL DEFAULT '', reading_time_sec INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL, last_read_at INTEGER NOT NULL DEFAULT 0, content_sha256 TEXT,
                web_content_sha256 TEXT, parser_version INTEGER NOT NULL DEFAULT 1, source_sha256 TEXT,
                source_charset TEXT, sync_position_revision INTEGER NOT NULL DEFAULT 0, sync_position_locator_json TEXT
            );
            CREATE TABLE spine (
                book_id TEXT NOT NULL, idx INTEGER NOT NULL, item_id TEXT NOT NULL, href TEXT NOT NULL,
                media_type TEXT NOT NULL, linear INTEGER NOT NULL DEFAULT 1, PRIMARY KEY (book_id, idx)
            );
            CREATE TABLE toc (
                book_id TEXT NOT NULL, ord INTEGER NOT NULL, title TEXT NOT NULL, href TEXT NOT NULL,
                spine_idx INTEGER NOT NULL, depth INTEGER NOT NULL DEFAULT 0, fragment TEXT, PRIMARY KEY (book_id, ord)
            );
            CREATE INDEX idx_toc_spine ON toc(book_id, spine_idx);
            CREATE INDEX idx_books_sha256 ON books(content_sha256);
            CREATE INDEX idx_books_web_content ON books(web_content_sha256);
            CREATE INDEX idx_books_recent ON books(MAX(last_read_at, added_at));
            CREATE TABLE bookmarks (
                id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, chapter_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL, excerpt TEXT NOT NULL, created_at INTEGER NOT NULL,
                locator_json TEXT, sync_id TEXT, sync_revision INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX idx_bm_book ON bookmarks(book_id);
            CREATE INDEX idx_bm_sync_id ON bookmarks(sync_id);
            CREATE TABLE reading_activity (
                day_key TEXT PRIMARY KEY, seconds INTEGER NOT NULL DEFAULT 0, pages INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE book_search_meta (
                book_id TEXT PRIMARY KEY, content_sha256 TEXT, parser_version INTEGER NOT NULL,
                indexed_chapters INTEGER NOT NULL DEFAULT 0, total_chapters INTEGER NOT NULL DEFAULT 0,
                complete INTEGER NOT NULL DEFAULT 0, uses_fts INTEGER NOT NULL DEFAULT 1,
                missing_chapters INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE book_search_blocks (
                id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, spine_idx INTEGER NOT NULL,
                block_idx INTEGER NOT NULL, norm_text TEXT NOT NULL, raw_text TEXT NOT NULL
            );
            CREATE INDEX idx_bsb_book_spine ON book_search_blocks(book_id, spine_idx);
            CREATE INDEX idx_bsb_book_id ON book_search_blocks(book_id, id);
            CREATE VIRTUAL TABLE book_search_fts USING fts4(book_id, spine_idx, block_idx, norm_text, tokenize=unicode61);
            CREATE TABLE annotations (
                id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'HIGHLIGHT',
                color_hex TEXT NOT NULL DEFAULT '#FDE047', note_text TEXT NOT NULL DEFAULT '', quote TEXT NOT NULL,
                spine_idx INTEGER NOT NULL, block_idx INTEGER NOT NULL, start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0, locator_json TEXT, created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL, sync_id TEXT, sync_revision INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX idx_ann_book_spine ON annotations(book_id, spine_idx, block_idx);
            CREATE INDEX idx_ann_sync_id ON annotations(sync_id);
            CREATE TABLE collections (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            );
            CREATE TABLE book_collections (
                collection_id TEXT NOT NULL, book_id TEXT NOT NULL, added_at INTEGER NOT NULL,
                PRIMARY KEY (collection_id, book_id)
            );
            CREATE INDEX idx_book_collections_book ON book_collections(book_id);
            CREATE INDEX idx_book_collections_col ON book_collections(collection_id);
            CREATE TABLE book_user_metadata (
                book_id TEXT PRIMARY KEY, title_override TEXT, author_override TEXT, description_override TEXT,
                series_name TEXT, series_index REAL, series_index_cleared INTEGER NOT NULL DEFAULT 0,
                imported_series_name TEXT, imported_series_index REAL, updated_at INTEGER NOT NULL
            );
            CREATE TABLE saved_views (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, search_query TEXT NOT NULL DEFAULT '',
                status_filter TEXT NOT NULL DEFAULT 'ALL', collection_id TEXT, series_filter TEXT,
                sort_by TEXT NOT NULL DEFAULT 'RECENT', created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            );
            CREATE TABLE reading_activity_modality (
                day_key TEXT PRIMARY KEY, reading_sec INTEGER NOT NULL DEFAULT 0, listening_sec INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE vocabulary_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, edition_key TEXT NOT NULL,
                surface_form TEXT NOT NULL, lemma TEXT NOT NULL, stressed_form TEXT NOT NULL DEFAULT '',
                definition TEXT NOT NULL DEFAULT '', translation TEXT NOT NULL DEFAULT '', source_lang TEXT NOT NULL DEFAULT 'uk',
                target_lang TEXT NOT NULL DEFAULT 'en', dictionary_name TEXT NOT NULL DEFAULT '',
                context_snippet TEXT NOT NULL DEFAULT '', spine_index INTEGER NOT NULL DEFAULT 0,
                block_index INTEGER NOT NULL DEFAULT 0, start_offset INTEGER NOT NULL DEFAULT 0,
                end_offset INTEGER NOT NULL DEFAULT 0, locator_json TEXT, review_count INTEGER NOT NULL DEFAULT 0,
                mastered INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            );
            CREATE INDEX idx_vocab_book ON vocabulary_entries(book_id, updated_at DESC);
            CREATE INDEX idx_vocab_lemma ON vocabulary_entries(book_id, lemma);
            CREATE TABLE glossary_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT, book_id TEXT NOT NULL, edition_key TEXT NOT NULL,
                canonical_name TEXT NOT NULL, disambiguator TEXT NOT NULL DEFAULT '', category TEXT NOT NULL DEFAULT 'CHARACTER',
                aliases_json TEXT NOT NULL DEFAULT '[]', first_spine_index INTEGER NOT NULL DEFAULT 0,
                first_block_index INTEGER NOT NULL DEFAULT 0, first_start_offset INTEGER NOT NULL DEFAULT 0,
                first_end_offset INTEGER NOT NULL DEFAULT 0, first_locator_json TEXT, source_kind TEXT NOT NULL DEFAULT 'MANUAL',
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            );
            CREATE TABLE glossary_facts (
                id INTEGER PRIMARY KEY AUTOINCREMENT, entry_id INTEGER NOT NULL, book_id TEXT NOT NULL,
                edition_key TEXT NOT NULL, fact_text TEXT NOT NULL, excerpt TEXT NOT NULL DEFAULT '',
                spine_index INTEGER NOT NULL DEFAULT 0, block_index INTEGER NOT NULL DEFAULT 0,
                start_offset INTEGER NOT NULL DEFAULT 0, end_offset INTEGER NOT NULL DEFAULT 0, locator_json TEXT,
                created_at INTEGER NOT NULL, FOREIGN KEY(entry_id) REFERENCES glossary_entries(id) ON DELETE CASCADE
            );
            CREATE INDEX idx_glossary_entries_edition ON glossary_entries(book_id, edition_key);
            CREATE INDEX idx_glossary_facts_entry ON glossary_facts(entry_id, spine_index, block_index);
            CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT NOT NULL);
            CREATE TABLE sync_outbox (
                event_id TEXT PRIMARY KEY, entity_type TEXT NOT NULL, sync_id TEXT NOT NULL, book_id TEXT NOT NULL,
                book_sha256 TEXT, edition_group_id TEXT NOT NULL, base_revision INTEGER NOT NULL DEFAULT 0,
                op TEXT NOT NULL, payload_json TEXT NOT NULL, client_updated_at_ms INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL
            );
            CREATE INDEX idx_sync_outbox_created ON sync_outbox(created_at_ms);
            CREATE TABLE sync_conflicts (
                id INTEGER PRIMARY KEY AUTOINCREMENT, entity_type TEXT NOT NULL, sync_id TEXT NOT NULL, book_id TEXT NOT NULL,
                local_json TEXT NOT NULL, remote_json TEXT NOT NULL, remote_device_label TEXT NOT NULL DEFAULT '',
                remote_updated_at_ms INTEGER NOT NULL DEFAULT 0, server_revision INTEGER NOT NULL DEFAULT 0,
                resolved INTEGER NOT NULL DEFAULT 0, created_at_ms INTEGER NOT NULL
            );
            CREATE INDEX idx_sync_conflicts_open ON sync_conflicts(resolved, created_at_ms);
        """.splitToSequence(';').map(String::trim).filter(String::isNotEmpty).forEach { db.execSQL(it) }
    }

    fun spoilerlessXRaySelectionPaginatedAndStrictJumpQualification(inst: Instrumentation) {
        val ctx = inst.targetContext
        val db = BookDatabase(ctx)
        val prefs = ReaderPreferences(ctx)
        val prevDictServer = prefs.dictionaryServerLookupEnabled
        val prevLayoutMode = prefs.readerLayoutModeEnum

        // Build a real multi-chapter Ukrainian EPUB with a same-paragraph disclosure in Ch. 3
        val epubFile = File(ctx.cacheDir, "xray_e2e_story.epub").apply { delete() }
        val ch3Text = "Марта взяла лист. Лише тоді вона зізналася: Сова — це я."
        ZipOutputStream(FileOutputStream(epubFile)).use { z ->
            z.putNextEntry(ZipEntry("mimetype"))
            z.write("application/epub+zip".toByteArray(StandardCharsets.US_ASCII))
            z.closeEntry()
            z.putNextEntry(ZipEntry("META-INF/container.xml"))
            z.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            z.closeEntry()
            z.putNextEntry(ZipEntry("OEBPS/content.opf"))
            z.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:xray-e2e</dc:identifier>
                    <dc:title>Хроніка Сови</dc:title>
                    <dc:creator>Тестовий Автор</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c3" href="ch3.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/>
                  </spine>
                </package>""".trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
            z.closeEntry()
            fun writeCh(name: String, body: String) {
                z.putNextEntry(ZipEntry("OEBPS/$name"))
                z.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>$name</title></head><body>$body</body></html>"""
                        .trimIndent().toByteArray(StandardCharsets.UTF_8)
                )
                z.closeEntry()
            }
            writeCh("ch1.xhtml", "<p>Марта лагодила годинник.</p><p>Біля мосту чекала Сова і ранкова варта.</p>")
            writeCh("ch2.xhtml", "<p>У майстерні працював Левко.</p>")
            writeCh("ch3.xhtml", "<p>$ch3Text</p>")
        }

        val book = epubFile.inputStream().use { db.importAcquiredEpub(it, epubFile.name) }
        try {
            // Enable remote dictionary consent to verify X-Ray never makes outbound requests
            prefs.dictionaryServerLookupEnabled = true

            db.updateProgress(book.id, 2, 0, addSeconds = 0, reachedEnd = false)
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            }
            val activity = inst.startActivitySync(intent) as ReaderActivity
            try {
                waitUntil(10_000L) { activity.isChapterCommittedForTest(2) }

                // 1. Exact selection BEFORE same-paragraph reveal ("Марта")
                val martaEnd = ch3Text.indexOf("Марта") + "Марта".length
                val dlgBefore = onUi(inst) { activity.openGlossaryForSelectionForTest(0, 0, martaEnd) }
                    ?: error("Selection X-Ray dialog did not open")
                waitUntil(5_000L) {
                    onUi(inst) {
                        val content = findViewByTag(dlgBefore, "glossary_list_container")
                        content != null && collectViewText(content).contains("Марта")
                    }
                }
                val textBefore = onUi(inst) { collectAllText(dlgBefore) }
                check("зізналася" !in textBefore) {
                    "Same-paragraph reveal leaked before selection cutoff: $textBefore"
                }
                onUi(inst) { dlgBefore.dismiss() }

                // 2. Strict citation jump rejects missing chapter and preserves reader position
                val badJump = onUi(inst) {
                    activity.tryJumpXRayCitationForTest(BookLocation(99, 0, 0, 5), null)
                }
                check(!badJump) { "Out-of-range citation jump must be rejected" }
                check(activity.isChapterCommittedForTest(2)) { "Reader position must remain on chapter 2 after rejected jump" }

                // 3. Switch to Paginated mode and open X-Ray cleanly using paginatedController anchor
                onUi(inst) {
                    prefs.readerLayoutModeEnum = ReaderLayoutMode.PAGINATED
                }
                val pagedDlg = onUi(inst) { activity.openGlossaryForTest(query = "ранкова варта") }
                    ?: error("Paginated X-Ray dialog did not open")
                waitUntil(5_000L) {
                    onUi(inst) {
                        val content = findViewByTag(pagedDlg, "glossary_list_container")
                        content != null && collectViewText(content).lowercase().contains("ранкова варта")
                    }
                }
                onUi(inst) { pagedDlg.dismiss() }
            } finally {
                onUi(inst) { activity.finish() }
                inst.waitForIdleSync()
            }
        } finally {
            prefs.dictionaryServerLookupEnabled = prevDictServer
            prefs.readerLayoutModeEnum = prevLayoutMode
            db.deleteBooks(listOf(book.id))
            epubFile.delete()
        }
    }

    /** Requires a native server with the two-row TR → UK translation pack installed. */
    fun optInTurkishTranslationDialogLiveJoin(inst: Instrumentation, serverOrigin: String, bearerToken: String) {
        withDictionaryHost(inst) { activity, db, prefs ->
            prefs.dictionaryServerLookupEnabled = true
            prefs.dictionaryServerOrigin = serverOrigin
            prefs.dictionaryServerToken = bearerToken
            prefs.dictionaryServerAllowExternal = false
            prefs.dictionarySourceLang = "auto"
            prefs.dictionaryTargetLang = "uk"
            val engine = LocalDictionaryEngine.loadDefault(activity)
            val book = BookRecord("turkish", "translation.epub", "Translation", "Author")
            val rows = mapOf("KIR" to "зламай", "KİR" to "бруд")
            val dialog = onUi(inst) {
                DictionaryLookupDialog.show(
                    activity, db, prefs, book, engine, "KIR", "", 0, 0, null,
                    onOpenVocabulary = {}, onAddToGlossary = { _, _ -> },
                )
            }
            try {
                fun view(tag: String) = checkNotNull(findViewByTag(dialog, tag)) as TextView
                val cached = AppStrings.t(activity, "кеш", "cached")
                val badge = AppStrings.t(activity, "Сервер · Переклад", "Server · Translate")
                for (order in listOf(rows.keys.toList(), rows.keys.reversed())) {
                    OptionalServerDictionaryClient.sharedCache.clear()
                    for (repeat in listOf(false, true)) {
                        for (word in order) {
                            onUi(inst) {
                                (view("dict_query_input") as EditText).setText(word)
                                check(view("dict_lookup_btn").performClick())
                                check(view("dict_server_translate_btn").performClick())
                            }
                            clickDialogItem(inst, "TR → UK")
                            waitUntil(5_000) {
                                inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Direction: tr → uk")
                                    .orEmpty().isNotEmpty()
                            }
                            clickDialogItem(inst, AppStrings.t(activity, "Надіслати", "Send"))
                            waitUntil(10_000) { onUi(inst) { badge in view("dict_direction_label").text } }
                            onUi(inst) {
                                check(("($cached)" in view("dict_direction_label").text) == repeat)
                                check(view("dict_translation").isShown && rows.getValue(word) in view("dict_translation").text)
                                val save = view("dict_save_vocab_btn")
                                check(save.isEnabled && save.performClick())
                            }
                            val saved = db.listVocabularyForBook(book.id).single { it.surfaceForm == word }
                            check(saved.translation == rows.getValue(word) && saved.sourceLang == "tr" && saved.targetLang == "uk")
                        }
                    }
                }
            } finally {
                onUi(inst) { dialog.dismiss() }
                OptionalServerDictionaryClient.sharedCache.clear()
            }
        }
    }

    fun optInServerDictionaryAndTranslationLiveJoin(
        inst: Instrumentation,
        serverOrigin: String = "http://127.0.0.1:18509",
        bearerToken: String,
    ) {
        val ctx = inst.targetContext
        val db = BookDatabase(ctx)
        val prefs = ReaderPreferences(ctx)
        val engine = LocalDictionaryEngine.loadDefault(ctx)
        val cache = ServerDictionaryCache()

        val prevDictServer = prefs.dictionaryServerLookupEnabled
        val prevOrigin = prefs.dictionaryServerOrigin
        val prevToken = prefs.dictionaryServerToken

        var epubFile: File? = null
        var book: com.holos.reader.epub.BookRecord? = null
        try {
            val createdEpub = createSyntheticUkrainianEpub(ctx, "d09_server_dict_join.epub")
            epubFile = createdEpub
            val importedBook = createdEpub.inputStream().use { db.importAcquiredEpub(it, createdEpub.name) }
            book = importedBook
            // 1. Separate consent from remote narration: server dictionary disabled -> Disabled (zero requests)
            prefs.dictionaryServerLookupEnabled = false
            prefs.dictionaryServerOrigin = serverOrigin
            prefs.dictionaryServerToken = bearerToken

            val disabledOutcome = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(
                    enabled = prefs.dictionaryServerLookupEnabled,
                    baseOrigin = serverOrigin,
                    bearerToken = bearerToken,
                ),
                request = DictionaryLookupRequest("м’ячем", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                cache = cache,
            )
            check(disabledOutcome is ServerLookupOutcome.Disabled) {
                "Expected Disabled when dictionary opt-in is off (even with remote narration on), got $disabledOutcome"
            }

            // 2. Enable opt-in server dictionary and verify live join against HolosReaderServer on port 18509
            prefs.dictionaryServerLookupEnabled = true
            val cfg = OptionalServerLookupConfig(
                enabled = true,
                baseOrigin = serverOrigin,
                bearerToken = bearerToken,
                allowExternalProviderTransfer = false,
            )

            // 2a. Lookup mode with inflected Ukrainian + curly apostrophe (м’ячем -> м'яч)
            val ballLookup = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("м’ячем", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            )
            check(ballLookup is ServerLookupOutcome.Success && !ballLookup.fromCache) {
                "Expected live server lookup Success (miss), got $ballLookup"
            }
            check(ballLookup.result.entries.first().lemma == "м'яч") {
                "Expected lemma м'яч, got ${ballLookup.result.entries.first().lemma}"
            }
            check(ballLookup.sourceVersion.startsWith("sha256:")) {
                "Expected sha256 sourceVersion, got ${ballLookup.sourceVersion}"
            }

            // 2b. Straight apostrophe variant hits cache (same normalized form, source, direction, privacy)
            val ballCached = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("м'ячем", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            )
            check(ballCached is ServerLookupOutcome.Success && ballCached.fromCache) {
                "Expected cache hit for straight apostrophe variant, got $ballCached"
            }

            // 2c. Translate mode with stressed homographs (замо́к lock vs за́мок castle)
            val lockTrans = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("замо\u0301к", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.TRANSLATE,
                cache = cache,
            )
            check(lockTrans is ServerLookupOutcome.Success && lockTrans.mode == DictionaryLookupMode.TRANSLATE) {
                "Expected live translate Success for замо́к, got $lockTrans"
            }
            check(lockTrans.translationText.contains("lock", ignoreCase = true)) {
                "Expected lock translation, got ${lockTrans.translationText}"
            }

            val castleTrans = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("за\u0301мок", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.TRANSLATE,
                cache = cache,
            )
            check(castleTrans is ServerLookupOutcome.Success && castleTrans.translationText.contains("castle", ignoreCase = true)) {
                "Expected castle translation for за́мок, got $castleTrans"
            }

            // 2d. Separately approved context sends distinct privacy-scoped request (never logged by server)
            val ctxLookup = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg.copy(allowApprovedContext = true),
                request = DictionaryLookupRequest("світанок", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                approvedContext = "AVD_PRIVATE_CANARY_40912",
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            )
            check(ctxLookup is ServerLookupOutcome.Success && ctxLookup.result.entries.first().translation.contains("dawn", ignoreCase = true)) {
                "Expected dawn lookup with approved context, got $ctxLookup"
            }

            // 2e. Unsupported language pair (uk -> de) -> Unsupported + clean local fallback
            val unsup = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "de"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.TRANSLATE,
                cache = cache,
            )
            check(unsup is ServerLookupOutcome.Unsupported) {
                "Expected Unsupported for uk->de, got $unsup"
            }

            // 2f. Cancellation -> Cancelled + clean local fallback
            val cancelled = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("столом", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                cancelled = AtomicBoolean(true),
                cache = cache,
            )
            check(cancelled is ServerLookupOutcome.Cancelled && cancelled.fallback.entries.first().lemma == "стіл") {
                "Expected Cancelled with local fallback стіл, got $cancelled"
            }

            // 3. UI check in ReaderActivity: popup shows separate Server Lookup & Server Translate buttons when opted in, and preserves reading position
            db.updateProgress(importedBook.id, 1, 1, addSeconds = 0, reachedEnd = false)
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, importedBook.id)
            }
            val activity = inst.startActivitySync(intent) as ReaderActivity
            try {
                waitUntil(10_000L) { activity.isChapterCommittedForTest(1) }
                val posBefore = onUi(inst) { activity.getCurrentReadingPositionForTest() }
                val dialog = onUi(inst) { activity.openDictionaryForTest("м’ячем", blockPosition = 1) }
                    ?: error("Dictionary dialog did not open")
                val lookupBtn = onUi(inst) { findViewByTag(dialog, "dict_server_lookup_btn") }
                val transBtn = onUi(inst) { findViewByTag(dialog, "dict_server_translate_btn") }
                check(lookupBtn != null && lookupBtn.visibility == View.VISIBLE) {
                    "Expected visible Server Lookup button when opted in"
                }
                check(transBtn != null && transBtn.visibility == View.VISIBLE) {
                    "Expected visible Server Translate button when opted in"
                }
                onUi(inst) { dialog.dismiss() }
                val posAfter = onUi(inst) { activity.getCurrentReadingPositionForTest() }
                check(posAfter == posBefore) { "Reading position changed: $posBefore -> $posAfter" }
            } finally {
                onUi(inst) { activity.finish() }
                inst.waitForIdleSync()
            }
        } finally {
            runCatching { prefs.dictionaryServerLookupEnabled = prevDictServer }
            runCatching { prefs.dictionaryServerOrigin = prevOrigin }
            runCatching { prefs.dictionaryServerToken = prevToken }
            book?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
            runCatching { epubFile?.delete() }
            runCatching { db.close() }
        }
    }

    private fun createSyntheticUkrainianEpub(ctx: android.content.Context, filename: String, extraMarker: String = "v1"): File {
        val out = File(ctx.cacheDir, filename)
        ZipOutputStream(FileOutputStream(out)).use { zos ->
            val mimeBytes = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry); zos.write(mimeBytes); zos.closeEntry()

            fun putText(path: String, text: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(text.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            putText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            putText(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:c09-$extraMarker</dc:identifier>
                    <dc:title>Літопис Тіні ($extraMarker)</dc:title>
                    <dc:creator>Тестовий Автор</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="c3" href="ch3.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/><itemref idref="c2"/><itemref idref="c3"/></spine>
                </package>""".trimIndent(),
            )
            putText(
                "OEBPS/nav.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li><li><a href="ch2.xhtml">Розділ 2</a></li><li><a href="ch3.xhtml">Розділ 3</a></li></ol></nav></body></html>""",
            )
            putText(
                "OEBPS/ch1.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Розділ 1 ($extraMarker)</h1><p>Олександр старший вів давній літопис у північній вежі.</p><p>Тінь промайнула біля воріт у сутінках.</p></body></html>""",
            )
            putText(
                "OEBPS/ch2.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Розділ 2</h1><p>Хлопці грали м’ячем біля старого муру.</p><p>На столі лежали кни́жками складені сувої.</p><p>Старий замок і залізний замо́к берегли таємницю.</p></body></html>""",
            )
            putText(
                "OEBPS/ch3.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>Розділ 3</h1><p>На світанку почали косити траву біля річки.</p><p>Шпигун на прізвисько Тінь відкрив ворота ворогам.</p></body></html>""",
            )
        }
        return out
    }

    private fun withDictionaryHost(inst: Instrumentation, block: (Activity, BookDatabase, ReaderPreferences) -> Unit) {
        val base = inst.targetContext
        val root = File(base.cacheDir, "dict-dialog-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
        }
        val saved = SharedPrefsSnapshot.capture(base, "holos_reader_prefs")
        try {
            val host = inst.startActivitySync(Intent(base, StatisticsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                BookDatabase(isolated).use { db ->
                    check(File(db.writableDatabase.path).parentFile == root)
                    block(host, db, ReaderPreferences(base))
                }
            } finally {
                onUi(inst) { host.finish() }
                inst.waitForIdleSync()
            }
        } finally {
            saved.restore()
            root.deleteRecursively()
        }
    }

    private fun clickDialogItem(inst: Instrumentation, text: String) {
        waitUntil(5_000) {
            inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty().any {
                it.text?.toString()?.equals(text, ignoreCase = true) == true &&
                    it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
    }

    private fun <T> onUi(inst: Instrumentation, block: () -> T): T {
        val ref = AtomicReference<T>()
        val err = AtomicReference<Throwable>()
        val latch = CountDownLatch(1)
        inst.runOnMainSync {
            try { ref.set(block()) } catch (t: Throwable) { err.set(t) } finally { latch.countDown() }
        }
        latch.await(10, TimeUnit.SECONDS)
        err.get()?.let { throw it }
        return ref.get()
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(100)
        }
        error("Timed out waiting for condition after ${timeoutMs}ms")
    }

    private fun findViewByTag(dialog: AlertDialog, tag: String): View? {
        val root = dialog.window?.decorView ?: return null
        return root.findViewWithTag(tag)
    }

    private fun collectAllText(dialog: AlertDialog): String =
        dialog.window?.decorView?.let(::collectViewText).orEmpty()

    private fun collectViewText(root: View): String {
        val sb = StringBuilder()
        fun walk(v: View) {
            if (v is TextView) sb.append(v.text).append('\n')
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return sb.toString()
    }
}
