package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CbzComicImporterTest {

    @Test
    fun sortsOutOfOrderComicFilenamesNaturallyAndIgnoresJunk() {
        val raw = listOf(
            "__MACOSX/._page1.png",
            "Thumbs.db",
            "page10.png",
            "page2.png",
            "page1.png",
            "page02.png",
            "page11.jpg",
            "notes.txt",
            "../escape.png",
        )
        val sorted = CbzComicImporter.sortImageNamesNaturally(raw)
        assertEquals(
            listOf("page1.png", "page2.png", "page02.png", "page10.png", "page11.jpg"),
            sorted,
        )
    }

    @Test
    fun parsesComicInfoXmlAndPlansPortraitAndRtlLtrSpreads() {
        val xml = """
            <ComicInfo>
              <Title>Starlight Express</Title>
              <Writer>A. Author</Writer>
              <Summary>Space manga test</Summary>
              <LanguageISO>ja</LanguageISO>
              <Manga>YesAndRightToLeft</Manga>
              <Pages>
                <Page Image="0" Type="FrontCover" Bookmark="Cover Art"/>
                <Page Image="3" DoublePage="true" Bookmark="Centerfold"/>
              </Pages>
            </ComicInfo>
        """.trimIndent()
        val meta = CbzComicImporter.parseComicInfoXml(xml)
        assertEquals("Starlight Express", meta.title)
        assertEquals("A. Author", meta.writer)
        assertEquals(ComicPageDirection.RTL, meta.direction)
        assertEquals(0, meta.coverPageIndex)
        assertTrue(3 in meta.doublePageIndices)
        assertEquals("Cover Art", meta.pageDescriptions[0])

        val pages = (0..4).map { idx ->
            ComicPageMeta(
                index = idx,
                sourceName = "p${idx + 1}.png",
                isCover = idx == meta.coverPageIndex,
                isDoublePage = idx in meta.doublePageIndices,
            )
        }

        // Portrait single-page mode
        val portrait = CbzComicImporter.planSpreads(pages, ComicPageDirection.RTL, ComicSpreadMode.SINGLE_PORTRAIT)
        assertEquals(5, portrait.size)
        assertEquals(0, portrait[0].rightPage?.index)
        assertNull(portrait[0].leftPage)

        // Two-page RTL spread mode: cover solo, [p2(left), p1(right)], double-page solo, p4 solo
        val rtlSpreads = CbzComicImporter.planSpreads(pages, ComicPageDirection.RTL, ComicSpreadMode.TWO_PAGE_SPREAD)
        assertEquals(4, rtlSpreads.size)
        assertEquals(listOf(0), rtlSpreads[0].readingOrderPages.map { it.index })
        assertEquals(listOf(1, 2), rtlSpreads[1].readingOrderPages.map { it.index })
        assertEquals(2, rtlSpreads[1].leftPage?.index)
        assertEquals(1, rtlSpreads[1].rightPage?.index)
        assertEquals(listOf(3), rtlSpreads[2].readingOrderPages.map { it.index })
        assertEquals(listOf(4), rtlSpreads[3].readingOrderPages.map { it.index })

        // Two-page LTR spread mode: [p1(left), p2(right)]
        val ltrSpreads = CbzComicImporter.planSpreads(pages, ComicPageDirection.LTR, ComicSpreadMode.TWO_PAGE_SPREAD)
        assertEquals(1, ltrSpreads[1].leftPage?.index)
        assertEquals(2, ltrSpreads[1].rightPage?.index)
    }

    @Test
    fun packagesCbzAndImageFolderDeterministicallyWithNaturalOrderAndBoundedDecodeCheck() {
        val fakePng1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val fakePng2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 5, 6, 7, 8)
        val fakePng10 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 10, 11, 12)

        val cbzFile = File.createTempFile("b11_comic_", ".cbz")
        val targetEpub1 = File.createTempFile("b11_comic_out1_", ".epub")
        val targetEpub2 = File.createTempFile("b11_comic_out2_", ".epub")
        val folderDir = Files.createTempDirectory("b11_comic_folder_").toFile()

        try {
            val comicInfo = """<ComicInfo><Title>Natural Order Test</Title><Manga>Yes</Manga></ComicInfo>"""
            ZipOutputStream(FileOutputStream(cbzFile)).use { zos ->
                fun add(name: String, bytes: ByteArray) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                add("page10.png", fakePng10)
                add("page2.png", fakePng2)
                add("page1.png", fakePng1)
                add("ComicInfo.xml", comicInfo.toByteArray(Charsets.UTF_8))
            }

            assertEquals(BookImportRegistry.Format.CBZ, BookImportRegistry.detectFormat(cbzFile, "test.cbz"))
            val res1 = CbzComicImporter.packageCbzToEpub(cbzFile, "test.cbz", targetEpub1)
            assertEquals(3, res1.pageCount)
            assertEquals(ComicPageDirection.RTL, res1.direction)
            assertEquals("Natural Order Test", res1.title)

            val meta = EpubStreamingParser.parsePackage(targetEpub1)
            assertEquals(3, meta.spine.size)
            val p1Blocks = EpubStreamingParser.parseChapterBlocks(targetEpub1, meta.spine[0])
            val p2Blocks = EpubStreamingParser.parseChapterBlocks(targetEpub1, meta.spine[1])
            val p3Blocks = EpubStreamingParser.parseChapterBlocks(targetEpub1, meta.spine[2])
            assertEquals("Page 1", p1Blocks.first().text)
            assertEquals("Page 2", p2Blocks.first().text)
            assertEquals("Page 3", p3Blocks.first().text)

            // Same pages in an image folder produce identical deterministic SHA-256!
            File(folderDir, "page10.png").writeBytes(fakePng10)
            File(folderDir, "page2.png").writeBytes(fakePng2)
            File(folderDir, "page1.png").writeBytes(fakePng1)
            File(folderDir, "ComicInfo.xml").writeText(comicInfo)
            val res2 = CbzComicImporter.packageImageFolderToEpub(folderDir, "folder_comic", targetEpub2)
            assertEquals(res1.sourceSha256, res2.sourceSha256)
            assertEquals(3, res2.pageCount)

            // Bounded decode check for oversized comic page (6000x9000)
            val sample = BoundedImageSizing.computeSampleSize(6000, 9000, 1080, 3240)
            val outPx = (6000L / sample) * (9000L / sample)
            assertTrue("Oversized comic page must decode <= 4MP, got $outPx", outPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)
        } finally {
            cbzFile.delete()
            targetEpub1.delete()
            targetEpub2.delete()
            folderDir.deleteRecursively()
        }
    }

    @Test(expected = CbzImportException::class)
    fun rejectsEmptyCbzArchiveCleanly() {
        val emptyZip = File.createTempFile("b11_empty_", ".cbz")
        val out = File.createTempFile("b11_empty_out_", ".epub")
        try {
            ZipOutputStream(FileOutputStream(emptyZip)).use { zos ->
                zos.putNextEntry(ZipEntry("readme.txt"))
                zos.write("no images".toByteArray())
                zos.closeEntry()
            }
            CbzComicImporter.packageCbzToEpub(emptyZip, "empty.cbz", out)
        } finally {
            emptyZip.delete()
            out.delete()
        }
    }
}
