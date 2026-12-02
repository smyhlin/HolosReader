package com.holos.reader.epub

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.ReaderActivity
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * End-to-end AVD instrumentation test for restore ID remapping of bookmarks and notes
 * across differing local book IDs with the same publication SHA, repeated spine hrefs,
 * font-size changes, cold reopen, and shifted/absent-anchor editions (#187, #215).
 */
object BookmarkNoteRestoreRemappingInstrumentedTests {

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

    private fun writeRepeatedHrefEpub(
        file: File,
        title: String,
        files: List<Pair<String, List<String>>>,
        spineFileIndices: List<Int>,
    ) {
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

            zos.putNextEntry(ZipEntry("META-INF/container.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>""".toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()

            val manifestItems = files.indices.joinToString("\n") { i ->
                """<item id="f$i" href="${files[i].first}" media-type="application/xhtml+xml"/>"""
            }
            val spineItems = spineFileIndices.joinToString("\n") { idx ->
                """<itemref idref="f$idx"/>"""
            }
            zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:a08-avd-fixture</dc:identifier>
    <dc:title>$title</dc:title>
    <dc:creator>A08 Instrumented</dc:creator>
    <dc:language>en</dc:language>
  </metadata>
  <manifest>$manifestItems</manifest>
  <spine>$spineItems</spine>
</package>""".toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()

            files.forEachIndexed { i, (href, paras) ->
                val body = paras.mapIndexed { pIdx, p -> """<p id="p${i}_$pIdx">$p</p>""" }.joinToString("\n")
                zos.putNextEntry(ZipEntry("OEBPS/$href"))
                zos.write(
                    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Section $i</title></head><body>$body</body></html>""".toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()
            }
        }
    }

    private fun visibleFirstPosition(activity: ReaderActivity): Int {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return -1
        return list.firstVisiblePosition
    }

    private fun visibleFirstBlockText(activity: ReaderActivity): String {
        val list = activity.window.decorView.findViewWithTag<ListView>("reader_blocks_list") ?: return ""
        val firstPos = list.firstVisiblePosition
        if (firstPos < 0 || firstPos >= (list.adapter?.count ?: 0)) return ""
        val child = list.getChildAt(0) ?: return ""
        return descendants(child).filterIsInstance<TextView>().map { it.text.toString() }.joinToString(" ")
    }

    private fun openStockTocSheet(instrumentation: Instrumentation, activity: ReaderActivity) {
        onMain(instrumentation) {
            val tocBtn = descendants(activity.window.decorView).firstOrNull { v ->
                val cd = v.contentDescription?.toString().orEmpty()
                cd.contains("Contents and bookmarks", ignoreCase = true) ||
                    cd.contains("Зміст і закладки", ignoreCase = true)
            } ?: error("Stock TOC button not found in ReaderActivity")
            tocBtn.performClick()
        }
        waitUntil {
            var visible = false
            onMain(instrumentation) {
                visible = activity.window.decorView.findViewWithTag<View>("toc_tab_contents")?.isShown == true
            }
            visible
        }
    }

    private const val PROCESS_DEATH_STATE_FILE = "c01_bookmark_reopen_state.txt"

    fun bookmarkAndNoteSurviveRestoreIdRemappingJumpFontChangeAndColdReopen(
        instrumentation: Instrumentation,
        leaveForColdReopen: Boolean = false,
    ) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val originalLang = prefs.appLanguage
        val originalFontSize = prefs.fontSizeSp
        val originalFooterHidden = prefs.footerTapHidden

        val epubV1 = File(target.cacheDir, "a08-avd-repeated-v1.epub")
        val epubV2Shifted = File(target.cacheDir, "a08-avd-repeated-v2-shifted.epub")
        val epubV3Absent = File(target.cacheDir, "a08-avd-absent-v3.epub")
        val backupZip = File(target.cacheDir, "a08-avd-lib-a-backup.zip")
        var bookB: BookRecord? = null
        var activity: ReaderActivity? = null
        var reopened: ReaderActivity? = null

        try {
            prefs.appLanguage = AppStrings.LANG_EN
            prefs.fontSizeSp = 18f
            prefs.footerTapHidden = false

            writeRepeatedHrefEpub(
                epubV1,
                title = "A08 Repeated Href AVD Fixture",
                files = listOf(
                    "ch0.xhtml" to listOf(
                        "Chapter zero unrelated note quote for isolation check.",
                        "Second paragraph of chapter zero.",
                    ),
                    "shared.xhtml" to (listOf(
                        "Shared interlude heading.",
                        "Leading intro paragraph one of the shared interlude.",
                        "Leading intro paragraph two of the shared interlude.",
                        "Leading intro paragraph three of the shared interlude.",
                        "Leading intro paragraph four of the shared interlude.",
                        "Repeated interlude body with occurrence-sensitive bookmark anchor.",
                    ) + (1..25).map { idx ->
                        "Trailing scrollable filler paragraph $idx of the shared interlude so ListView can anchor block 5 at the top of the viewport across font sizes."
                    }),
                ),
                spineFileIndices = listOf(0, 1, 1), // spine 0=ch0, spine 1=shared(occ 0), spine 2=shared(occ 1)
            )

            // --- Library A: import book, add occ-1 bookmark + ch0 note + occ-1 highlight, export backup ---
            val bookA = db.importFromUri(android.net.Uri.fromFile(epubV1), epubV1.name)
            val spineA = db.getAllSpineHrefs(bookA.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
            check(spineA.size == 3) { "Expected 3 spine items, got ${spineA.size}" }
            val blocksCh0 = ZipFile(db.getBookFile(bookA)).use { EpubStreamingParser.parseChapterWithAnchors(it, spineA[0]).blocks }
            val blocksShared = ZipFile(db.getBookFile(bookA)).use { EpubStreamingParser.parseChapterWithAnchors(it, spineA[2]).blocks }

            val bmLocA = PublicationLocatorResolver.capture(
                publicationId = bookA.id, contentSha256 = bookA.contentSha256, spine = spineA,
                spineIndex = 2, blocks = blocksShared, blockIndex = 5, startOffset = 0, endOffset = 42,
            )
            check(bmLocA.hrefOccurrence == 1) { "Expected hrefOccurrence=1, got ${bmLocA.hrefOccurrence}" }
            db.addBookmark(bookA.id, chapterIndex = 2, blockIndex = 5, excerpt = blocksShared[5].text.take(60), locatorJson = bmLocA.toJson())

            val noteLocA = PublicationLocatorResolver.capture(
                publicationId = bookA.id, contentSha256 = bookA.contentSha256, spine = spineA,
                spineIndex = 0, blocks = blocksCh0, blockIndex = 0, startOffset = 0, endOffset = 33,
            )
            db.addAnnotation(
                BookAnnotation(
                    bookId = bookA.id, kind = AnnotationKind.NOTE, colorHex = AnnotationColor.BLUE.hex,
                    noteText = "Unrelated note in chapter 0", quote = noteLocA.quote, spineIndex = 0, blockIndex = 0,
                    startOffset = noteLocA.startOffset, endOffset = noteLocA.endOffset, locatorJson = noteLocA.toJson(),
                ),
            )

            val occ1HlLocA = PublicationLocatorResolver.capture(
                publicationId = bookA.id, contentSha256 = bookA.contentSha256, spine = spineA,
                spineIndex = 2, blocks = blocksShared, blockIndex = 5, startOffset = 0, endOffset = 23,
            )
            db.addAnnotation(
                BookAnnotation(
                    bookId = bookA.id, kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.YELLOW.hex,
                    noteText = "", quote = occ1HlLocA.quote, spineIndex = 2, blockIndex = 5,
                    startOffset = occ1HlLocA.startOffset, endOffset = occ1HlLocA.endOffset, locatorJson = occ1HlLocA.toJson(),
                ),
            )

            FileOutputStream(backupZip).use { fos ->
                PortableLibraryBackup.exportArchive(db.createBackupStore(prefs), fos, includePublications = true)
            }

            // --- Library B: remove bookA and re-import same EPUB under a differing local bookId ---
            db.deleteBooks(listOf(bookA.id))
            val importedB = db.importFromUri(android.net.Uri.fromFile(epubV1), epubV1.name)
            bookB = importedB
            check(importedB.id != bookA.id) { "Expected differing local bookIds, got same ${importedB.id}" }
            check(importedB.contentSha256 == bookA.contentSha256) { "Expected identical SHA across libraries" }

            // Local highlight in Library B on 1st copy (occ 0) with identical block/offsets/quote
            val spineB = db.getAllSpineHrefs(importedB.id).mapIndexed { i, h -> SpineItem(i, "s$i", h, "application/xhtml+xml") }
            val occ0HlLocB = PublicationLocatorResolver.capture(
                publicationId = importedB.id, contentSha256 = importedB.contentSha256, spine = spineB,
                spineIndex = 1, blocks = blocksShared, blockIndex = 5, startOffset = 0, endOffset = 23,
            )
            db.addAnnotation(
                BookAnnotation(
                    bookId = importedB.id, kind = AnnotationKind.HIGHLIGHT, colorHex = AnnotationColor.GREEN.hex,
                    noteText = "", quote = occ0HlLocB.quote, spineIndex = 1, blockIndex = 5,
                    startOffset = occ0HlLocB.startOffset, endOffset = occ0HlLocB.endOffset, locatorJson = occ0HlLocB.toJson(),
                ),
            )

            // Real MERGE restore into Library B
            val report = PortableLibraryBackup.restoreArchive(db.createBackupStore(prefs), backupZip, RestoreMode.MERGE)
            check(report.booksMerged >= 1) { "Expected booksMerged>=1, got ${report.booksMerged}" }
            check(report.bookmarksAdded >= 1) { "Expected bookmarksAdded>=1, got ${report.bookmarksAdded}" }
            check(report.annotationsAdded >= 2) { "Expected annotationsAdded>=2 (ch0 note + occ1 highlight), got ${report.annotationsAdded} | report=$report | mergedAnns=${db.listAnnotations(importedB.id)}" }

            // Verify persisted SQLite bookmark & annotations have remapped publicationId == importedB.id
            val mergedBms = db.listBookmarks(importedB.id)
            check(mergedBms.size == 1) { "Expected 1 merged bookmark, got ${mergedBms.size}" }
            val mergedBmLoc = requireNotNull(PublicationLocator.fromJson(mergedBms[0].locatorJson)) {
                "Merged bookmark locatorJson missing"
            }
            check(mergedBmLoc.publicationId == importedB.id) {
                "Bookmark locatorJson retained stale publicationId=${mergedBmLoc.publicationId} instead of ${importedB.id}"
            }
            check(mergedBmLoc.hrefOccurrence == 1) { "Expected hrefOccurrence=1, got ${mergedBmLoc.hrefOccurrence}" }

            val mergedAnns = db.listAnnotations(importedB.id)
            check(mergedAnns.size == 3) { "Expected 3 annotations (ch0 note + occ0 + occ1), got ${mergedAnns.size}" }
            check(mergedAnns.all { it.bookId == importedB.id && it.locator()?.publicationId == importedB.id }) {
                "Every annotation must carry remapped publicationId=${importedB.id}"
            }

            // Reset progress to chapter 0 block 0 so bookmark jump visibly changes spine from 0 -> 2
            db.updateProgress(importedB.id, 0, 0)

            // --- Launch ReaderActivity, jump via Bookmarks tab to occ-1, change font size, cold reopen ---
            val intent = Intent(target, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, importedB.id)
            }
            val reader = instrumentation.startActivitySync(intent) as ReaderActivity
            activity = reader

            waitUntil(diag = { "pos=${visibleFirstPosition(reader)} text='${visibleFirstBlockText(reader).take(60)}'" }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstBlockText(reader).contains("Chapter zero unrelated note quote")
                }
                ok
            }

            // Jump to merged occurrence-1 bookmark via Stock TOC Bookmarks tab
            openStockTocSheet(instrumentation, reader)
            onMain(instrumentation) {
                reader.window.decorView.findViewWithTag<View>("toc_tab_bookmarks").performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) == 1
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil(diag = {
                "pos=${visibleFirstPosition(reader)} ch=${db.getBook(importedB.id)?.lastChapterIndex} text='${visibleFirstBlockText(reader).take(60)}'"
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader) == 5 &&
                        visibleFirstBlockText(reader).contains("Repeated interlude body with occurrence-sensitive bookmark anchor") &&
                        db.getBook(importedB.id)?.lastChapterIndex == 2
                }
                ok
            }

            // Font-size change while on spine 2 block 1 must not drift position
            onMain(instrumentation) { prefs.fontSizeSp = 26f }
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstPosition(reader) == 5) {
                    "Font-size change drifted block position from 5 to ${visibleFirstPosition(reader)}"
                }
                check(db.getBook(importedB.id)?.lastChapterIndex == 2) {
                    "Font-size change drifted spine index from 2 to ${db.getBook(importedB.id)?.lastChapterIndex}"
                }
            }

            // Cold reopen ReaderActivity -> must reopen on spine 2 block 1
            onMain(instrumentation) { reader.finish() }
            SystemClock.sleep(500L)
            activity = null
            val savedBeforeReopen = db.getBook(importedB.id)
            check(savedBeforeReopen?.lastChapterIndex == 2 && savedBeforeReopen.lastBlockIndex == 5) {
                "Expected persisted progress (2, 5) before cold reopen, got (${savedBeforeReopen?.lastChapterIndex}, ${savedBeforeReopen?.lastBlockIndex})"
            }

            val reader2 = instrumentation.startActivitySync(intent) as ReaderActivity
            reopened = reader2
            waitUntil(diag = {
                "pos=${visibleFirstPosition(reader2)} ch=${db.getBook(importedB.id)?.lastChapterIndex} blk=${db.getBook(importedB.id)?.lastBlockIndex} text='${visibleFirstBlockText(reader2).take(60)}'"
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader2) == 5 &&
                        visibleFirstBlockText(reader2).contains("Repeated interlude body with occurrence-sensitive bookmark anchor") &&
                        db.getBook(importedB.id)?.lastChapterIndex == 2
                }
                ok
            }

            if (leaveForColdReopen) {
                // Persist staged bookId + original prefs for genuine process-death verification
                File(target.filesDir, PROCESS_DEATH_STATE_FILE).writeText(
                    "${importedB.id}\n$originalLang\n$originalFontSize\n$originalFooterHidden",
                )
                return
            }

            // Exercise actual user navigation after reopen: jump back to chapter 0 via TOC
            // and verify delayed startup callbacks do not yank the user back to (2, 5).
            openStockTocSheet(instrumentation, reader2)
            onMain(instrumentation) {
                reader2.window.decorView.findViewWithTag<View>("toc_tab_contents").performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = reader2.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) >= 3
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = reader2.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil(diag = {
                "pos=${visibleFirstPosition(reader2)} ch=${db.getBook(importedB.id)?.lastChapterIndex} text='${visibleFirstBlockText(reader2).take(60)}'"
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(reader2) == 0 &&
                        visibleFirstBlockText(reader2).contains("Chapter zero unrelated note quote") &&
                        db.getBook(importedB.id)?.lastChapterIndex == 0
                }
                ok
            }
            SystemClock.sleep(300L)
            onMain(instrumentation) {
                check(visibleFirstPosition(reader2) == 0 && db.getBook(importedB.id)?.lastChapterIndex == 0) {
                    "Delayed startup callback yanked user away from chapter 0 after navigation: pos=${visibleFirstPosition(reader2)} ch=${db.getBook(importedB.id)?.lastChapterIndex}"
                }
            }

            // --- Shifted & Absent-Anchor Edition checks using persisted remapped locators ---
            writeRepeatedHrefEpub(
                epubV2Shifted,
                title = "A08 Shifted Edition",
                files = listOf(
                    "prologue.xhtml" to listOf("Prologue shifting repeated href spine indices."),
                    "ch0.xhtml" to listOf("Chapter zero unrelated note quote for isolation check."),
                    "shared.xhtml" to listOf(
                        "Shared interlude heading.",
                        "Leading intro paragraph one of the shared interlude.",
                        "Leading intro paragraph two of the shared interlude.",
                        "Leading intro paragraph three of the shared interlude.",
                        "Leading intro paragraph four of the shared interlude.",
                        "Repeated interlude body with occurrence-sensitive bookmark anchor.",
                    ),
                ),
                spineFileIndices = listOf(0, 1, 2, 2), // occ 0 -> spine 2, occ 1 -> spine 3
            )
            val metaV2 = EpubStreamingParser.parsePackage(epubV2Shifted)
            val blocksV2Shared = ZipFile(epubV2Shifted).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV2.spine[3]).blocks }
            val shiftedRes = PublicationLocatorResolver.resolve(mergedBmLoc, importedB.id, "sha-shifted-v2", metaV2.spine) { blocksV2Shared }
            val relocated = shiftedRes as? LocatorResolution.Relocated
                ?: error("Expected Relocated to spine 3 on shifted edition, got $shiftedRes")
            check(relocated.spineIndex == 3 && relocated.blockIndex == 5 && relocated.reason == "spine_shifted") {
                "Unexpected shifted resolution: $relocated"
            }

            writeRepeatedHrefEpub(
                epubV3Absent,
                title = "A08 Absent Anchor Edition",
                files = listOf(
                    "ch0.xhtml" to listOf("Rewritten chapter zero without prior quote."),
                    "shared.xhtml" to listOf("Rewritten interlude with absent anchor."),
                ),
                spineFileIndices = listOf(0, 1, 1),
            )
            val metaV3 = EpubStreamingParser.parsePackage(epubV3Absent)
            val blocksV3Ch0 = ZipFile(epubV3Absent).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV3.spine[0]).blocks }
            val blocksV3Shared = ZipFile(epubV3Absent).use { EpubStreamingParser.parseChapterWithAnchors(it, metaV3.spine[2]).blocks }
            val absentRes = PublicationLocatorResolver.resolve(mergedBmLoc, importedB.id, "sha-absent-v3", metaV3.spine) { idx ->
                if (idx == 0) blocksV3Ch0 else blocksV3Shared
            }
            check(absentRes == LocatorResolution.Unresolved("quote_not_found")) {
                "Expected Unresolved(quote_not_found), got $absentRes"
            }
            val mismatchRes = PublicationLocatorResolver.resolve(mergedBmLoc, "other-book-id", "sha-absent-v3", metaV3.spine) { blocksV3Shared }
            check(mismatchRes == LocatorResolution.Unresolved("publication_mismatch")) {
                "Expected Unresolved(publication_mismatch), got $mismatchRes"
            }
            check(ChapterAnnotationResolver.resolveForChapter(importedB.id, "sha-absent-v3", metaV3.spine, 0, blocksV3Ch0, mergedAnns).isEmpty()) {
                "Absent-anchor edition must paint zero bogus spans"
            }
            val statuses = ChapterAnnotationResolver.inspectBookAnnotations(importedB.id, "sha-absent-v3", metaV3.spine, mergedAnns) { idx ->
                if (idx == 0) blocksV3Ch0 else blocksV3Shared
            }
            val ch0Status = statuses.first { it.annotation.noteText == "Unrelated note in chapter 0" }
            check(ch0Status.kind == AnnotationResolutionKind.UNRESOLVED && ch0Status.reason == "quote_not_found") {
                "Expected ch0 note UNRESOLVED(quote_not_found), got $ch0Status"
            }
        } finally {
            activity?.let { act -> runCatching { onMain(instrumentation) { act.finish() } } }
            reopened?.let { act -> runCatching { onMain(instrumentation) { act.finish() } } }
            if (!leaveForColdReopen) {
                prefs.appLanguage = originalLang
                prefs.fontSizeSp = originalFontSize
                prefs.footerTapHidden = originalFooterHidden
                bookB?.let { runCatching { db.deleteBooks(listOf(it.id)) } }
                epubV1.delete()
                epubV2Shifted.delete()
                epubV3Absent.delete()
                backupZip.delete()
            }
        }
    }

    /**
     * Runs in a brand-new OS process after `adb shell am force-stop com.holos.reader.diagnostic`
     * to verify genuine process-death reopen lands on occurrence-1 (spine 2, block 5) and respects
     * subsequent user navigation.
     */
    fun verifyColdReopenAfterForceStop(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val prefs = ReaderPreferences(target)
        val stateFile = File(target.filesDir, PROCESS_DEATH_STATE_FILE)
        check(stateFile.exists()) { "Missing staged process-death state file: ${stateFile.absolutePath}" }
        val lines = stateFile.readLines()
        val bookId = lines.getOrNull(0)?.trim().orEmpty()
        val origLang = lines.getOrNull(1)?.trim() ?: AppStrings.LANG_EN
        val origFont = lines.getOrNull(2)?.toFloatOrNull() ?: 18f
        val origFooterHidden = lines.getOrNull(3)?.toBooleanStrictOrNull() ?: false
        check(bookId.isNotEmpty()) { "Staged bookId is empty" }

        var reader: ReaderActivity? = null
        try {
            val saved = requireNotNull(db.getBook(bookId)) { "Staged book $bookId missing from DB after force-stop" }
            check(saved.lastChapterIndex == 2 && saved.lastBlockIndex == 5) {
                "Expected persisted (2, 5) after force-stop, got (${saved.lastChapterIndex}, ${saved.lastBlockIndex})"
            }
            val intent = Intent(target, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ReaderActivity.EXTRA_BOOK_ID, bookId)
            }
            val act = instrumentation.startActivitySync(intent) as ReaderActivity
            reader = act
            waitUntil(diag = {
                "pos=${visibleFirstPosition(act)} ch=${db.getBook(bookId)?.lastChapterIndex} blk=${db.getBook(bookId)?.lastBlockIndex} text='${visibleFirstBlockText(act).take(60)}'"
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(act) == 5 &&
                        visibleFirstBlockText(act).contains("Repeated interlude body with occurrence-sensitive bookmark anchor") &&
                        db.getBook(bookId)?.lastChapterIndex == 2
                }
                ok
            }

            // User navigation after genuine process-death reopen must stick
            openStockTocSheet(instrumentation, act)
            onMain(instrumentation) {
                act.window.decorView.findViewWithTag<View>("toc_tab_contents").performClick()
            }
            waitUntil {
                var ok = false
                onMain(instrumentation) {
                    val tocList = act.window.decorView.findViewWithTag<ListView>("toc_list_view")
                    ok = (tocList?.adapter?.count ?: 0) >= 3
                }
                ok
            }
            onMain(instrumentation) {
                val tocList = act.window.decorView.findViewWithTag<ListView>("toc_list_view")
                tocList.performItemClick(tocList.getChildAt(0), 0, tocList.adapter.getItemId(0))
            }
            waitUntil(diag = {
                "pos=${visibleFirstPosition(act)} ch=${db.getBook(bookId)?.lastChapterIndex} text='${visibleFirstBlockText(act).take(60)}'"
            }) {
                var ok = false
                onMain(instrumentation) {
                    ok = visibleFirstPosition(act) == 0 &&
                        visibleFirstBlockText(act).contains("Chapter zero unrelated note quote") &&
                        db.getBook(bookId)?.lastChapterIndex == 0
                }
                ok
            }
        } finally {
            reader?.let { act -> runCatching { onMain(instrumentation) { act.finish() } } }
            prefs.appLanguage = origLang
            prefs.fontSizeSp = origFont
            prefs.footerTapHidden = origFooterHidden
            runCatching { db.deleteBooks(listOf(bookId)) }
            stateFile.delete()
            File(target.cacheDir, "a08-avd-repeated-v1.epub").delete()
            File(target.cacheDir, "a08-avd-lib-a-backup.zip").delete()
        }
    }
}
