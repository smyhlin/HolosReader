package com.holos.reader.ui

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BookRecord
import com.holos.reader.epub.BookSearchIndex
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.Fb2Importer
import com.holos.reader.tts.ReaderPreferences
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation test for FictionBook FB2 & single-book FB2.ZIP (#208):
 * - UTF-8 FB2, Windows-1251 FB2, single-book FB2.ZIP, same-payload deduplication
 * - Nested headings, poems, notes, embedded illustration, preserved META-INF/holos-source.fb2
 * - Real inline note marker tap -> footnote preview dialog -> cross-file jump to ch_notes.xhtml
 * - Return after reflow (typography font-size change + Activity recreation reflow)
 * - Cross-file semantic backlink tap from ch_notes.xhtml back to originating chapter/block
 * - In-book search hit, bookmark persistence, cold reopen, and ordinary EPUB 3 control
 */
object Fb2ReaderInstrumentedTests {

    private val tinyPngB64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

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
        error("Timed out after ${timeoutMs}ms waiting for FB2 Reader condition$extra")
    }

    private fun utf8Fb2Fixture(): ByteArray = """<?xml version="1.0" encoding="utf-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
  <description>
    <title-info>
      <genre>prose_classic</genre>
      <author>
        <first-name>Леся</first-name>
        <last-name>Українка</last-name>
      </author>
      <book-title>Лісова пісня — Еталон A07</book-title>
      <annotation>
        <p>Детермінований тестовий FB2-примірник для перевірки виносок, віршів та ілюстрацій.</p>
      </annotation>
      <lang>uk</lang>
      <coverpage>
        <image l:href="#cover.png"/>
      </coverpage>
    </title-info>
  </description>
  <body>
    <title><p>Лісова пісня — Еталон A07</p></title>
    <section id="ch1">
      <title><p>Дія перша: Весна в лісі</p></title>
      <epigraph>
        <p>Зоряний вітер Карпат шепоче над водою.</p>
      </epigraph>
      <p>Старезний густий предковічний ліс на Волині прокидається після зими<a type="note" l:href="#note1">[1]</a>.</p>
      <p>Над озером стелиться легкий туман, а серед верб чути сопілку Лукаша<a type="note" l:href="#note2">[2]</a>.</p>
      <image l:href="#illus1.png" alt="Лісове озеро на світанку" title="Лісове озеро на світанку"/>
      <section id="sec-poem">
        <title><p>Пісня Мавки</p></title>
        <poem>
          <stanza>
            <v>Ні! Я жива! Я буду вічно жити!</v>
            <v>Я в серці маю те, що не вмирає.</v>
          </stanza>
        </poem>
        <section id="sec-deep">
          <title><p>Глибокий підрозділ</p></title>
          <p>Трирівнева вкладеність заголовків та збереження координат блоків.</p>
        </section>
      </section>
    </section>
    <section id="ch2">
      <title><p>Дія друга: Осінній перевал</p></title>
      <p>Золотий лист вкриває стежку до перевалу, де зберігається маркер пошуку Кристальний Маяк A07.</p>
      <p>Тут завершується другий розділ контрольного тексту для закладок і холодного перезапуску.</p>
    </section>
  </body>
  <body name="notes">
    <title><p>Примітки</p></title>
    <section id="note1">
      <title><p>1</p></title>
      <p>Волинський ліс — місце дії драми-феєрії, де переплітаються природа і міфологія.</p>
    </section>
    <section id="note2">
      <title><p>2</p></title>
      <p>Сопілка Лукаша пробуджує Мавку весняною мелодією.</p>
    </section>
  </body>
  <binary id="cover.png" content-type="image/png">$tinyPngB64</binary>
  <binary id="illus1.png" content-type="image/png">$tinyPngB64</binary>
</FictionBook>""".toByteArray(Charsets.UTF_8)

    private fun cp1251Fb2Fixture(): ByteArray = """<?xml version="1.0" encoding="windows-1251"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
  <description>
    <title-info>
      <author><first-name>Іван</first-name><last-name>Франко</last-name></author>
      <book-title>Захар Беркут — CP1251 A07</book-title>
      <lang>uk</lang>
    </title-info>
  </description>
  <body>
    <section>
      <title><p>Розділ перший</p></title>
      <p>Тухольська долина зустрічає ранок у кодуванні windows-1251 без спотворень.</p>
    </section>
  </body>
</FictionBook>""".toByteArray(Charset.forName("windows-1251"))

    private fun writeControlEpub(file: File) {
        file.parentFile?.mkdirs()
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
            val entries = mapOf(
                "META-INF/container.xml" to """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""",
                "OEBPS/content.opf" to """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:a07-control-epub</dc:identifier>
    <dc:title>EPUB Контроль A07</dc:title>
    <dc:creator>Тестовий Автор</dc:creator>
    <dc:language>uk</dc:language>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="ch1"/></spine>
</package>""",
                "OEBPS/nav.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Розділ 1</a></li></ol></nav></body></html>""",
                "OEBPS/ch1.xhtml" to """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<body><h1>Розділ 1</h1><p>Контрольний EPUB-файл імпортується без регресій.</p></body></html>""",
            )
            for ((path, body) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun tapSubstringInVisibleTextView(
        instrumentation: Instrumentation,
        activity: ReaderActivity,
        needle: String,
    ) {
        onMain(instrumentation) {
            val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                ?: error("reader_blocks_list not found")
            var targetTv: TextView? = null
            var charIdx = -1
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i) ?: continue
                for (tv in descendants(child).filterIsInstance<TextView>()) {
                    val text = tv.text?.toString().orEmpty()
                    val pos = text.indexOf(needle)
                    if (pos >= 0 && tv.layout != null) {
                        targetTv = tv
                        charIdx = pos + (needle.length / 2)
                        break
                    }
                }
                if (targetTv != null) break
            }
            val tv = targetTv ?: error("Visible TextView containing '$needle' not found")
            val layout = checkNotNull(tv.layout) { "TextView layout is null for '$needle'" }
            val line = layout.getLineForOffset(charIdx)
            val localX = layout.getPrimaryHorizontal(charIdx) + tv.totalPaddingLeft - tv.scrollX
            val localY = ((layout.getLineTop(line) + layout.getLineBottom(line)) / 2f) + tv.totalPaddingTop - tv.scrollY
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, localX, localY, 0)
            try {
                tv.dispatchTouchEvent(down)
            } finally {
                down.recycle()
            }
            tv.performClick()
        }
    }

    private fun visibleBlocksText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            for (tv in descendants(child).filterIsInstance<TextView>()) {
                sb.append(tv.text).append('\n')
            }
        }
        return sb.toString()
    }

    fun verifiesFb2ImportInlineNoterefReturnAfterReflowAndEpubControl(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val origLang = prefs.appLanguage
        val origFont = prefs.fontSizeSp

        val utf8Bytes = utf8Fb2Fixture()
        val cp1251Bytes = cp1251Fb2Fixture()
        val utf8File = File(target.cacheDir, "a07-utf8.fb2").apply { writeBytes(utf8Bytes) }
        val cp1251File = File(target.cacheDir, "a07-cp1251.fb2").apply { writeBytes(cp1251Bytes) }
        val zipFile = File(target.cacheDir, "a07-utf8.fb2.zip").apply {
            ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("__MACOSX/._a07-utf8.fb2"))
                zos.write("junk".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("a07-utf8.fb2"))
                zos.write(utf8Bytes)
                zos.closeEntry()
            }
        }
        val epubFile = File(target.cacheDir, "a07-control.epub").also(::writeControlEpub)

        val importedIds = mutableListOf<String>()
        var reader: ReaderActivity? = null
        var recreated: ReaderActivity? = null
        var reopened: ReaderActivity? = null
        var controlReader: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.fontSizeSp = 18f

            // 1. Real imports: UTF-8 FB2, Windows-1251 FB2, single-book FB2.ZIP (same-payload dedup), EPUB control
            val utf8Book = db.importFromUri(Uri.fromFile(utf8File), utf8File.name)
            importedIds.add(utf8Book.id)
            check(utf8Book.title == "Лісова пісня — Еталон A07") { "Unexpected UTF-8 title: ${utf8Book.title}" }
            check(utf8Book.author.contains("Українка")) { "Unexpected author: ${utf8Book.author}" }
            check(utf8Book.chapterCount == 3) { "Expected 3 chapters (2 body + notes), got ${utf8Book.chapterCount}" }

            val countAfterUtf8 = db.listBooks().size
            val dedupBook = db.importFromUri(Uri.fromFile(zipFile), zipFile.name)
            check(dedupBook.id == utf8Book.id) { "Single-book FB2.ZIP with identical payload did not dedup: ${dedupBook.id} != ${utf8Book.id}" }
            check(db.listBooks().size == countAfterUtf8) { "Book count changed after duplicate FB2.ZIP import" }

            val cp1251Book = db.importFromUri(Uri.fromFile(cp1251File), cp1251File.name)
            importedIds.add(cp1251Book.id)
            check(cp1251Book.title == "Захар Беркут — CP1251 A07") { "CP1251 title mojibake: ${cp1251Book.title}" }

            val controlBook = db.importFromUri(Uri.fromFile(epubFile), epubFile.name)
            importedIds.add(controlBook.id)
            check(controlBook.title == "EPUB Контроль A07") { "Control EPUB title mismatch: ${controlBook.title}" }

            // 2. Verify preserved original META-INF/holos-source.fb2 bytes & nested TOC / poems / image
            val storedUtf8 = db.getBookFile(utf8Book)
            val meta = EpubStreamingParser.parsePackage(storedUtf8)
            check(meta.toc.any { it.title == "Дія перша: Весна в лісі" && it.depth == 0 })
            check(meta.toc.any { it.title == "Пісня Мавки" && it.depth == 1 && it.fragment == "sec-poem" })
            check(meta.toc.any { it.title == "Глибокий підрозділ" && it.depth == 2 && it.fragment == "sec-deep" })
            ZipFile(storedUtf8).use { zf ->
                val rawSaved = EpubStreamingParser.extractEntryBytes(zf, Fb2Importer.SOURCE_ENTRY_PATH)
                check(rawSaved != null && rawSaved.contentEquals(utf8Bytes)) {
                    "META-INF/holos-source.fb2 did not match original UTF-8 FB2 bytes"
                }
            }
            ZipFile(db.getBookFile(cp1251Book)).use { zf ->
                val rawCpSaved = EpubStreamingParser.extractEntryBytes(zf, Fb2Importer.SOURCE_ENTRY_PATH)
                check(rawCpSaved != null && rawCpSaved.contentEquals(cp1251Bytes)) {
                    "META-INF/holos-source.fb2 did not match original CP1251 FB2 bytes"
                }
            }

            // 3. Open UTF-8 FB2 in ReaderActivity and verify illustration, poem, and REAL inline note tap
            val intent = Intent(target, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, utf8Book.id)
            }
            reader = instrumentation.startActivitySync(intent) as ReaderActivity
            val act = checkNotNull(reader)

            waitUntil(diag = { "ch1 text=${visibleBlocksText(act).take(180)}" }) {
                var ready = false
                onMain(instrumentation) {
                    ready = visibleBlocksText(act).contains("Волині прокидається після зими[1]")
                }
                ready
            }
            // Verify embedded illustration block renders an ImageView with alt-text description when scrolled into view
            val ch1Parsed = ZipFile(storedUtf8).use { zf -> EpubStreamingParser.parseChapterWithAnchors(zf, meta.spine[0]) }
            val imgBlockIdx = ch1Parsed.blocks.indexOfFirst { it.imageEntryPath != null }
            check(imgBlockIdx >= 0) { "Expected embedded IMAGE block in FB2 chapter 1" }
            check(ch1Parsed.blocks.any { it.text.contains("Ні! Я жива! Я буду вічно жити!") }) { "Expected poem verse in FB2 chapter 1" }
            onMain(instrumentation) {
                val list = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ?: error("reader_blocks_list not found")
                list.setSelection(imgBlockIdx)
            }
            waitUntil(diag = {
                var d = ""
                onMain(instrumentation) {
                    val list = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    val ivs = list?.let { descendants(it).filterIsInstance<ImageView>().toList() }.orEmpty()
                    d = "first=${list?.firstVisiblePosition} count=${list?.childCount} ivs=${ivs.map { "${it.tag}/${it.drawable != null}/${it.contentDescription}" }} txt=${visibleBlocksText(act).take(120)}"
                }
                d
            }) {
                var hasImage = false
                onMain(instrumentation) {
                    val list = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    hasImage = list != null && descendants(list).filterIsInstance<ImageView>().any {
                        it.drawable != null
                    } && visibleBlocksText(act).contains("Лісове озеро на світанку")
                }
                hasImage
            }
            // Scroll back to top of Chapter 1 for the inline note marker tap
            onMain(instrumentation) {
                val list = act.window.decorView.findViewWithTag<ListView>("reader_blocks_list")
                    ?: error("reader_blocks_list not found")
                list.setSelection(0)
            }
            waitUntil(diag = { "ch1 top text=${visibleBlocksText(act).take(180)}" }) {
                var ready = false
                onMain(instrumentation) {
                    ready = visibleBlocksText(act).contains("Волині прокидається після зими[1]")
                }
                ready
            }

            // 4. CRITICAL #208 CHECK: Tap real inline note marker "[1]" -> preview dialog -> Jump to note
            tapSubstringInVisibleTextView(instrumentation, act, "[1]")

            waitUntil(diag = { "activeInlineNoteDialog=${act.activeInlineNoteDialog}" }) {
                var shown = false
                onMain(instrumentation) {
                    val dlg: AlertDialog? = act.activeInlineNoteDialog
                    shown = dlg != null && dlg.isShowing
                }
                shown
            }

            onMain(instrumentation) {
                val dlg = checkNotNull(act.activeInlineNoteDialog) { "Inline note dialog missing" }
                val msg = dlg.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
                check(msg.contains("Волинський ліс — місце дії драми-феєрії")) {
                    "Unexpected footnote dialog preview: '$msg'"
                }
                dlg.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            }

            // Verify navigation landed on ch_notes.xhtml AND return chip is visible
            waitUntil(diag = { "notes text=${visibleBlocksText(act).take(120)}" }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(act)
                    val chip = act.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ok = txt.contains("Волинський ліс — місце дії драми-феєрії") &&
                        chip?.visibility == View.VISIBLE
                }
                ok
            }

            // 5. CRITICAL #208 CHECK: Reflow (font-size change + Activity recreation) then Return!
            onMain(instrumentation) { prefs.fontSizeSp = 24f }
            val recreateMonitor = instrumentation.addMonitor(ReaderActivity::class.java.name, null, false)
            onMain(instrumentation) { act.recreate() }
            recreated = instrumentation.waitForMonitorWithTimeout(recreateMonitor, 10_000L) as? ReaderActivity
            instrumentation.removeMonitor(recreateMonitor)
            val reflowedAct = checkNotNull(recreated) { "Recreated ReaderActivity after reflow did not appear" }

            waitUntil(diag = { "reflowed notes text=${visibleBlocksText(reflowedAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reflowedAct)
                    val chip = reflowedAct.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ok = txt.contains("Волинський ліс") && chip?.visibility == View.VISIBLE
                }
                ok
            }

            // Tap return chip after reflow -> must return directly to Chapter 1 at the originating block!
            onMain(instrumentation) {
                val chip = reflowedAct.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ?: error("reader_return_nav_chip missing after reflow")
                chip.performClick()
            }

            waitUntil(diag = { "after return text=${visibleBlocksText(reflowedAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) {
                    val txt = visibleBlocksText(reflowedAct)
                    val chip = reflowedAct.window.decorView.findViewWithTag<View>("reader_return_nav_chip")
                    ok = txt.contains("Волині прокидається після зими[1]") && chip?.visibility != View.VISIBLE
                }
                ok
            }

            // 6. Also verify inline note [2] -> Jump to note -> semantic backlink "↩" returns to Chapter 1
            tapSubstringInVisibleTextView(instrumentation, reflowedAct, "[2]")
            waitUntil {
                var shown = false
                onMain(instrumentation) { shown = reflowedAct.activeInlineNoteDialog?.isShowing == true }
                shown
            }
            onMain(instrumentation) {
                val dlg = checkNotNull(reflowedAct.activeInlineNoteDialog)
                val msg = dlg.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
                check(msg.contains("Сопілка Лукаша")) { "Unexpected note2 preview: '$msg'" }
                dlg.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            }
            waitUntil(diag = { "note2 text=${visibleBlocksText(reflowedAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) { ok = visibleBlocksText(reflowedAct).contains("Сопілка Лукаша") }
                ok
            }
            tapSubstringInVisibleTextView(instrumentation, reflowedAct, "↩")
            waitUntil(diag = { "after backlink text=${visibleBlocksText(reflowedAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) { ok = visibleBlocksText(reflowedAct).contains("сопілку Лукаша[2]") }
                ok
            }

            // 7. In-book search hit in Chapter 2
            val searchHits = ZipFile(storedUtf8).use { zf ->
                BookSearchIndex.indexBookIncremental(
                    db = db.writableDatabase,
                    bookId = utf8Book.id,
                    contentSha256 = utf8Book.contentSha256,
                    parserVersion = EpubStreamingParser.PARSER_VERSION,
                    totalChapters = meta.spine.size,
                    cancelled = AtomicBoolean(false),
                    loadChapterBlocks = { chIdx -> EpubStreamingParser.parseChapterWithAnchors(zf, meta.spine[chIdx]).blocks },
                )
                BookSearchIndex.search(
                    db = db.readableDatabase,
                    book = utf8Book,
                    spine = meta.spine,
                    chapterTitles = meta.spine.associate { it.index to "Ch ${it.index + 1}" },
                    query = "Кристальний Маяк A07",
                )
            }
            check(searchHits.isNotEmpty() && searchHits.first().spineIndex == 1) {
                "Expected search hit in Chapter 2 (spineIndex=1), got $searchHits"
            }

            // 8. Bookmark + Cold Reopen on Chapter 2
            onMain(instrumentation) { reflowedAct.finish() }
            SystemClock.sleep(400L)
            db.addBookmark(utf8Book.id, 1, 1, "Кристальний Маяк A07")
            db.updateProgress(utf8Book.id, chapterIndex = 1, blockIndex = 1)
            check(db.listBookmarks(utf8Book.id).any { it.chapterIndex == 1 && it.excerpt.contains("Кристальний Маяк A07") }) {
                "Bookmark was not persisted in BookDatabase"
            }

            reopened = instrumentation.startActivitySync(intent) as ReaderActivity
            val coldAct = checkNotNull(reopened)
            waitUntil(diag = { "cold reopen text=${visibleBlocksText(coldAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) { ok = visibleBlocksText(coldAct).contains("Кристальний Маяк A07") }
                ok
            }
            check(db.listBookmarks(utf8Book.id).isNotEmpty()) { "Bookmark missing after cold reopen" }
            onMain(instrumentation) { coldAct.finish() }
            SystemClock.sleep(250L)

            // 9. Ordinary EPUB 3 control regression check
            val controlIntent = Intent(target, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, controlBook.id)
            }
            controlReader = instrumentation.startActivitySync(controlIntent) as ReaderActivity
            val ctrlAct = checkNotNull(controlReader)
            waitUntil(diag = { "control epub text=${visibleBlocksText(ctrlAct).take(120)}" }) {
                var ok = false
                onMain(instrumentation) { ok = visibleBlocksText(ctrlAct).contains("Контрольний EPUB-файл імпортується без регресій.") }
                ok
            }
        } finally {
            runCatching { onMain(instrumentation) { controlReader?.finish() } }
            runCatching { onMain(instrumentation) { reopened?.finish() } }
            runCatching { onMain(instrumentation) { recreated?.finish() } }
            runCatching { onMain(instrumentation) { reader?.finish() } }
            prefs.appLanguage = origLang
            prefs.fontSizeSp = origFont
            if (importedIds.isNotEmpty()) runCatching { db.deleteBooks(importedIds) }
            runCatching { utf8File.delete() }
            runCatching { cp1251File.delete() }
            runCatching { zipFile.delete() }
            runCatching { epubFile.delete() }
        }
    }
}
