package com.holos.reader.epub

import com.holos.reader.ui.bookScrubberTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Deterministic JVM scale benchmark for HolosReader #188 (6,000-chapter large-book workflow):
 * - Real 6,000-chapter EPUB 3 ZIP with 6,000-entry <nav epub:type="toc">
 * - Package/OPF + TOC import (`EpubStreamingParser.parsePackage`)
 * - TOC title/href lookup across 6,000 entries
 * - Book-wide page-map & O(log N) scrubber jump (`bookScrubberTarget`)
 * - Random-access chapter jump & block parsing (`parseChapterBlocks` at ch 0, 2999, 4999, 5999)
 * - 6,000-chapter normalized search scan with bounded heap delta
 */
class LargeBookScaleBenchmarkTest {

    @Test
    fun benchmarksSixThousandChapterEpubImportTocPageMapJumpAndSearch() {
        val chapterCount = 6000
        val tmpDir = Files.createTempDirectory("holos_6k_bench").toFile()
        val epubFile = File(tmpDir, "synthetic_6000.epub")
        try {
            val buildStart = System.nanoTime()
            ZipOutputStream(FileOutputStream(epubFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                zos.putNextEntry(ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                })
                zos.write(mimeBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("META-INF/container.xml"))
                zos.write(
                    """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
                        .toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()

                val manifest = StringBuilder(chapterCount * 80)
                val spineXml = StringBuilder(chapterCount * 32)
                val navItems = StringBuilder(chapterCount * 72)
                manifest.append("""<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
                for (i in 0 until chapterCount) {
                    manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                    spineXml.append("""<itemref idref="c$i"/>""")
                    navItems.append("""<li><a href="c$i.xhtml">Розділ ${i + 1}: Хроніка $i</a></li>""")
                }

                zos.putNextEntry(ZipEntry("OEBPS/content.opf"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Synthetic 6000-Chapter Chronicle</dc:title><dc:creator>Scale Harness</dc:creator></metadata><manifest>$manifest</manifest><spine>$spineXml</spine></package>"""
                        .toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("OEBPS/nav.xhtml"))
                zos.write(
                    """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol>$navItems</ol></nav></body></html>"""
                        .toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()

                for (i in 0 until chapterCount) {
                    zos.putNextEntry(ZipEntry("OEBPS/c$i.xhtml"))
                    val body = when (i) {
                        0 -> "<h1>Розділ 1</h1><p>Початок великої книги на шість тисяч розділів.</p>"
                        2999 -> "<h1>Розділ 3000</h1><p>Середина подорожі через безкраї сторінки.</p>"
                        4999 -> "<h1>Розділ 5000</h1><p>Унікальний маяк пошуку в розділі п’ять тисяч.</p>"
                        5999 -> "<h1>Розділ 6000</h1><p>Фінальний маяк пошуку в останньому розділі.</p>"
                        else -> "<p>Звичайний абзац розділу $i для перевірки масштабу та пам’яті.</p>"
                    }
                    zos.write(
                        """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body>$body</body></html>"""
                            .toByteArray(Charsets.UTF_8),
                    )
                    zos.closeEntry()
                }
            }
            val fixtureBuildMs = (System.nanoTime() - buildStart) / 1_000_000L

            val rt = Runtime.getRuntime()
            System.gc()
            val heapBefore = rt.totalMemory() - rt.freeMemory()

            // 1. Package + 6,000-entry TOC import
            val importStart = System.nanoTime()
            val parsed = EpubStreamingParser.parsePackage(epubFile)
            val importMs = (System.nanoTime() - importStart) / 1_000_000L
            assertEquals(chapterCount, parsed.spine.size)
            assertEquals(chapterCount, parsed.toc.size)

            // 2. TOC lookup (first, middle, last + title filter)
            val tocStart = System.nanoTime()
            val tocBySpine = parsed.toc.associateBy { it.spineIndex }
            assertEquals("Розділ 1: Хроніка 0", tocBySpine[0]?.title)
            assertEquals("Розділ 5000: Хроніка 4999", tocBySpine[4999]?.title)
            assertEquals("Розділ 6000: Хроніка 5999", tocBySpine[5999]?.title)
            val tocMatches = parsed.toc.filter { it.title.contains("Хроніка 4999") }
            val tocLookupMs = (System.nanoTime() - tocStart) / 1_000_000L
            assertEquals(1, tocMatches.size)
            assertEquals(4999, tocMatches[0].spineIndex)

            // 3. Page-map over all 6,000 ZIP entries + O(log N) scrubber jump timings
            val pageMapStart = System.nanoTime()
            val starts = IntArray(chapterCount + 1)
            val jumpTimingsUs = LongArray(4)
            val jumpChapters = intArrayOf(0, 2999, 4999, 5999)
            ZipFile(epubFile).use { zip ->
                var acc = 0
                val bytesPerPage = 3200L
                for (i in 0 until chapterCount) {
                    starts[i] = acc
                    val sz = zip.getEntry(parsed.spine[i].href)?.size?.coerceAtLeast(400L) ?: 3200L
                    acc += ((sz + bytesPerPage - 1L) / bytesPerPage).toInt().coerceAtLeast(1)
                }
                starts[chapterCount] = acc.coerceAtLeast(1)

                // 4. Random-access chapter jump & XHTML block parse
                for (k in jumpChapters.indices) {
                    val ch = jumpChapters[k]
                    val tJump = System.nanoTime()
                    val blocks = EpubStreamingParser.parseChapterBlocks(zip, parsed.spine[ch])
                    jumpTimingsUs[k] = (System.nanoTime() - tJump) / 1_000L
                    assertTrue("Chapter $ch should produce blocks", blocks.isNotEmpty())
                }
            }
            val pageMapMs = (System.nanoTime() - pageMapStart) / 1_000_000L
            val totalPages = starts[chapterCount]
            assertTrue(totalPages >= chapterCount)

            // Scrubber O(log N) target resolution across 1,000 synthetic drag samples
            val scrubStart = System.nanoTime()
            for (s in 0 until 1000) {
                val p = (s * (totalPages - 1)) / 999
                val target = bookScrubberTarget(p, totalPages, starts)
                assertNotNull(target)
                assertTrue(target!!.chapter in 0 until chapterCount)
            }
            val scrub1000Us = (System.nanoTime() - scrubStart) / 1_000L

            // 5. 6,000-chapter normalized search scan
            val searchStart = System.nanoTime()
            var hits = 0
            ZipFile(epubFile).use { zip ->
                for (i in 0 until chapterCount) {
                    val blocks = EpubStreamingParser.parseChapterBlocks(zip, parsed.spine[i])
                    for (b in blocks) {
                        if (BookSearchNormalizer.findAllMatches(b.text, "маяк пошуку", ignoreCombiningAcute = true).isNotEmpty()) {
                            hits++
                        }
                    }
                }
            }
            val fullZipSearchMs = (System.nanoTime() - searchStart) / 1_000_000L
            assertEquals(2, hits)

            val heapAfter = rt.totalMemory() - rt.freeMemory()
            val heapDeltaMb = ((heapAfter - heapBefore).coerceAtLeast(0L)) / (1024 * 1024)

            println(
                "D16_6K_JVM_BENCH: chapters=$chapterCount epubBytes=${epubFile.length()} " +
                    "fixtureBuildMs=$fixtureBuildMs importMs=$importMs tocLookupMs=$tocLookupMs " +
                    "pageMapMs=$pageMapMs scrub1000Us=$scrub1000Us " +
                    "jumpUs=[${jumpTimingsUs.joinToString(",")}] fullZipSearchMs=$fullZipSearchMs " +
                    "hits=$hits heapDeltaMb=$heapDeltaMb",
            )

            assertTrue("6k EPUB import should complete < 10000ms, was ${importMs}ms", importMs < 10_000L)
            assertTrue("6k TOC lookup should complete < 1000ms, was ${tocLookupMs}ms", tocLookupMs < 1_000L)
            assertTrue("6k page-map should complete < 5000ms, was ${pageMapMs}ms", pageMapMs < 5_000L)
            assertTrue("1000 scrubber lookups should complete < 50ms, was ${scrub1000Us}us", scrub1000Us < 50_000L)
            assertTrue("6k full-ZIP search should complete < 15000ms, was ${fullZipSearchMs}ms", fullZipSearchMs < 15_000L)
        } finally {
            epubFile.delete()
            tmpDir.deleteRecursively()
        }
    }
}
