package com.holos.reader.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import com.holos.reader.epub.BookDatabase
import com.holos.reader.epub.BoundedImageSizing
import com.holos.reader.epub.CbzComicImporter
import com.holos.reader.epub.ComicPageDirection
import com.holos.reader.epub.EpubSession
import com.holos.reader.epub.EpubStreamingParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Live AVD verification for #210 (CBZ & image-folder comic import), strictly separate from #189.
 */
object CbzComicInstrumentedTests {

    private fun pngBytes(w: Int, h: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun onMain(instrumentation: Instrumentation, block: () -> Unit) {
        var err: Throwable? = null
        instrumentation.runOnMainSync {
            try { block() } catch (t: Throwable) { err = t }
        }
        err?.let { throw it }
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                yieldAll(descendants(root.getChildAt(i)))
            }
        }
    }

    private fun waitUntil(timeoutMs: Long, diag: () -> String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(60)
        }
        error("Timed out after ${timeoutMs}ms: ${diag()}")
    }

    fun verifiesCbzAndFolderImportOrderingBoundedDecodeAndColdResume(instrumentation: Instrumentation) {
        val target = instrumentation.targetContext
        val db = BookDatabase(target)
        val cbzFile = File(target.cacheDir, "b11_210_comic_${System.currentTimeMillis()}.cbz")
        val folderDir = File(target.cacheDir, "b11_210_folder_${System.currentTimeMillis()}").apply { mkdirs() }
        val folderEpub = File(target.cacheDir, "b11_210_folder_out_${System.currentTimeMillis()}.epub")
        var cbzBookId: String? = null
        var folderBookId: String? = null
        var activity1: ReaderActivity? = null
        var activity2: ReaderActivity? = null

        try {
            val page1Bytes = pngBytes(400, 600, Color.rgb(200, 50, 50))
            val page2Bytes = pngBytes(2400, 3200, Color.rgb(50, 180, 70)) // oversized page -> bounded decode
            val page10Bytes = pngBytes(400, 600, Color.rgb(50, 70, 210))
            val comicInfo = """
                <ComicInfo>
                  <Title>B11 Manga Volume 1</Title>
                  <Writer>Test Mangaka</Writer>
                  <Manga>YesAndRightToLeft</Manga>
                  <Pages>
                    <Page Image="0" Type="FrontCover" Bookmark="Cover Page One"/>
                    <Page Image="1" Bookmark="Second Page Oversized"/>
                    <Page Image="2" Bookmark="Tenth Page Final"/>
                  </Pages>
                </ComicInfo>
            """.trimIndent()

            // Intentionally write out-of-order entries: page10, page2, page1
            ZipOutputStream(FileOutputStream(cbzFile)).use { zos ->
                fun put(name: String, bytes: ByteArray) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                put("page10.png", page10Bytes)
                put("page2.png", page2Bytes)
                put("page1.png", page1Bytes)
                put("ComicInfo.xml", comicInfo.toByteArray(Charsets.UTF_8))
            }

            // 1. Import CBZ via BookDatabase.importFromUri
            val record = checkNotNull(db.importFromUri(Uri.fromFile(cbzFile), cbzFile.name)) {
                "Failed to import CBZ comic via BookDatabase"
            }
            cbzBookId = record.id
            check(record.title == "B11 Manga Volume 1") { "Unexpected comic title: ${record.title}" }

            // Verify natural ordering + bounded decode of oversized page2 (2400x3200 -> <= 4MP)
            val storedFile = db.getBookFile(record)
            val meta = EpubStreamingParser.parsePackage(storedFile)
            check(meta.spine.size == 3) { "Expected 3 comic pages, got ${meta.spine.size}" }
            val p1 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[0]).first()
            val p2 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[1]).first()
            val p3 = EpubStreamingParser.parseChapterBlocks(storedFile, meta.spine[2]).first()
            check(p1.text == "Cover Page One") { "Expected Page 1 first, got ${p1.text}" }
            check(p2.text == "Second Page Oversized") { "Expected Page 2 second, got ${p2.text}" }
            check(p3.text == "Tenth Page Final") { "Expected Page 10 third, got ${p3.text}" }

            EpubSession(storedFile).use { session ->
                val bmp = checkNotNull(session.loadImage(p2.imageEntryPath!!, 1080)) {
                    "Expected oversized comic page 2 to decode"
                }
                val px = bmp.width.toLong() * bmp.height.toLong()
                check(px in 1L..BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS) {
                    "Oversized comic page exceeded 4MP bound: ${bmp.width}x${bmp.height}"
                }
            }

            // 2. Open CBZ in ReaderActivity, save position at chapter 1 (Page 2), finish, and cold resume!
            val intent1 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity1 = instrumentation.startActivitySync(intent1) as ReaderActivity
            waitUntil(8_000L, diag = { "waiting for CBZ page 1 ImageView" }) {
                var ok = false
                onMain(instrumentation) {
                    val lv = descendants(activity1!!.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    ok = lv != null && descendants(lv).filterIsInstance<ImageView>().any {
                        it.contentDescription?.toString()?.contains("Cover Page One") == true
                    }
                }
                ok
            }

            // Advance to Page 2 via the actual UI "Next chapter →" control, verify Page 2 loads, then finish
            waitUntil(6_000L, diag = { "waiting for Next chapter button on CBZ page 1" }) {
                var clicked = false
                onMain(instrumentation) {
                    val lv = descendants(activity1!!.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    if (lv != null) {
                        val nextBtn = descendants(lv).filterIsInstance<android.widget.TextView>().firstOrNull {
                            val t = it.text?.toString().orEmpty()
                            t.contains("→")
                        }
                        if (nextBtn != null) {
                            nextBtn.performClick()
                            clicked = true
                        }
                    }
                }
                clicked
            }
            waitUntil(8_000L, diag = { "waiting for CBZ page 2 after Next click" }) {
                var ok = false
                onMain(instrumentation) {
                    val lv = descendants(activity1!!.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    ok = lv != null && descendants(lv).filterIsInstance<ImageView>().any {
                        it.contentDescription?.toString()?.contains("Second Page Oversized") == true
                    }
                }
                ok
            }
            onMain(instrumentation) { activity1?.finish() }
            activity1 = null
            instrumentation.waitForIdleSync()
            // Wait briefly for async progress flush before cold reopen
            waitUntil(4_000L, diag = { "waiting for persisted lastChapterIndex=1" }) {
                db.getBook(record.id)?.lastChapterIndex == 1
            }

            // Cold reopen -> must resume directly at Page 2 ("Second Page Oversized")
            val intent2 = Intent(target, ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, record.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity2 = instrumentation.startActivitySync(intent2) as ReaderActivity
            waitUntil(8_000L, diag = { "waiting for cold-resumed CBZ page 2 ImageView" }) {
                var ok = false
                onMain(instrumentation) {
                    val lv = descendants(activity2!!.window.decorView).filterIsInstance<ListView>().firstOrNull()
                    ok = lv != null && descendants(lv).filterIsInstance<ImageView>().any {
                        it.contentDescription?.toString()?.contains("Second Page Oversized") == true
                    }
                }
                ok
            }
            onMain(instrumentation) { activity2?.finish() }
            activity2 = null

            // 3. Image-folder import check
            File(folderDir, "10.png").writeBytes(page10Bytes)
            File(folderDir, "2.png").writeBytes(page2Bytes)
            File(folderDir, "1.png").writeBytes(page1Bytes)
            val packagedFolder = CbzComicImporter.packageImageFolderToEpub(folderDir, "Folder Comic", folderEpub)
            check(packagedFolder.pageCount == 3) { "Expected 3 folder comic pages" }
            check(packagedFolder.direction == ComicPageDirection.LTR) { "Default folder comic direction should be LTR" }
            val folderRec = checkNotNull(db.importFromUri(Uri.fromFile(folderEpub), "Folder Comic.epub")) {
                "Failed to import packaged image-folder comic"
            }
            folderBookId = folderRec.id
        } finally {
            onMain(instrumentation) {
                activity1?.finish()
                activity2?.finish()
            }
            cbzBookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            folderBookId?.let { runCatching { db.deleteBooks(listOf(it)) } }
            cbzFile.delete()
            folderEpub.delete()
            folderDir.deleteRecursively()
        }
    }
}
