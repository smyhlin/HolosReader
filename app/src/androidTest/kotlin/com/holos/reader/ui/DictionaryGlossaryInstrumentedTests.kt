package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.epub.BookDatabase
import com.holos.reader.glossary.BookLocation
import com.holos.reader.glossary.GlossaryCategory
import com.holos.reader.glossary.GlossaryEntry
import com.holos.reader.glossary.GlossaryFact
import com.holos.reader.glossary.GlossarySpoilerFilter
import com.holos.reader.glossary.GlossaryStore
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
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

            // Two characters sharing the same canonical name and alias "Тінь" in Edition A
            val id1 = db.addGlossaryEntry(
                GlossaryEntry(
                    bookId = bookA.id,
                    editionKey = edKeyA,
                    canonicalName = "Олександр",
                    disambiguator = "старший",
                    category = GlossaryCategory.CHARACTER,
                    aliases = listOf("Тінь"),
                    firstLocation = BookLocation(0, 0),
                )
            )
            val id2 = db.addGlossaryEntry(
                GlossaryEntry(
                    bookId = bookA.id,
                    editionKey = edKeyA,
                    canonicalName = "Олександр",
                    disambiguator = "шпигун",
                    category = GlossaryCategory.CHARACTER,
                    aliases = listOf("Тінь"),
                    firstLocation = BookLocation(0, 1),
                )
            )
            db.addGlossaryFact(GlossaryFact(entryId = id1, bookId = bookA.id, editionKey = edKeyA, factText = "Літописець вежі.", location = BookLocation(0, 0)))
            db.addGlossaryFact(GlossaryFact(entryId = id2, bookId = bookA.id, editionKey = edKeyA, factText = "Прибув до брами.", location = BookLocation(0, 1)))
            db.addGlossaryFact(GlossaryFact(entryId = id2, bookId = bookA.id, editionKey = edKeyA, factText = "СПОЙЛЕР: зрадив фортецю у розділі 3.", location = BookLocation(2, 1)))

            // Edition B must remain isolated (zero leaked entries from Edition A)
            check(db.listGlossaryEntries(bookB.id, edKeyB).isEmpty()) {
                "Edition B leaked glossary entries from Edition A"
            }

            // Open ReaderActivity at Chapter 0 (index 0) and search inflected alias "Тінню"
            db.updateProgress(bookA.id, 0, 1, addSeconds = 0, reachedEnd = false)
            val intent = Intent(ctx, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, bookA.id)
            }
            val activity = inst.startActivitySync(intent) as ReaderActivity
            try {
                waitUntil(10_000L) { activity.isChapterCommittedForTest(0) }
                val glossaryDialog = onUi(inst) { activity.openGlossaryForTest(query = "Тінню") }
                    ?: error("Glossary dialog did not open")

                val revealBtn = onUi(inst) { findViewByTag(glossaryDialog, "glossary_reveal_$id2") }
                check(revealBtn != null) { "Expected spoiler reveal button for future Ch. 3 fact at Ch. 1 position" }

                // Verify spoiler text is NOT shown before reveal, and IS shown after tapping reveal
                val textBefore = onUi(inst) { collectAllText(glossaryDialog) }
                check("старший" in textBefore && "шпигун" in textBefore) {
                    "Expected both disambiguated characters for alias 'Тінь': $textBefore"
                }
                check("СПОЙЛЕР" !in textBefore) {
                    "Future spoiler leaked before explicit reveal: $textBefore"
                }

                onUi(inst) { revealBtn.performClick() }
                val textAfterReveal = onUi(inst) { collectAllText(glossaryDialog) }
                check("СПОЙЛЕР" in textAfterReveal) {
                    "Expected spoiler fact after explicit reveal: $textAfterReveal"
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

    private fun collectAllText(dialog: AlertDialog): String {
        val root = dialog.window?.decorView ?: return ""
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
