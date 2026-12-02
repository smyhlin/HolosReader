package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EpubFixedLayoutTest {

    private fun buildEpub(entries: Map<String, ByteArray>): File {
        val f = File.createTempFile("fxl_test_", ".epub")
        f.deleteOnExit()
        ZipOutputStream(FileOutputStream(f)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return f
    }

    private fun minimalPng(width: Int, height: Int): ByteArray {
        val b = ByteArray(24)
        b[0] = 0x89.toByte(); b[1] = 0x50; b[2] = 0x4E; b[3] = 0x47
        b[4] = 0x0D; b[5] = 0x0A; b[6] = 0x1A; b[7] = 0x0A
        b[16] = (width shr 24).toByte(); b[17] = (width shr 16).toByte()
        b[18] = (width shr 8).toByte(); b[19] = width.toByte()
        b[20] = (height shr 24).toByte(); b[21] = (height shr 16).toByte()
        b[22] = (height shr 8).toByte(); b[23] = height.toByte()
        return b
    }

    private val containerXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent().toByteArray()

    @Test
    fun parsesOpfRenditionMetadataSpineOverridesAndProgression() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:fxl-mixed-1</dc:identifier>
                <dc:title>Mixed FXL Anthology</dc:title>
                <dc:creator>Test Author</dc:creator>
                <dc:language>uk</dc:language>
                <meta property="rendition:layout">pre-paginated</meta>
                <meta property="rendition:orientation">landscape</meta>
                <meta property="rendition:spread">landscape</meta>
                <meta property="rendition:viewport">width=1200, height=1600</meta>
              </metadata>
              <manifest>
                <item id="p1" href="p1.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="p2.xhtml" media-type="application/xhtml+xml"/>
                <item id="p3" href="p3.svg" media-type="image/svg+xml"/>
                <item id="p4" href="p4.png" media-type="image/png"/>
              </manifest>
              <spine page-progression-direction="rtl">
                <itemref idref="p1" properties="rendition:page-spread-center"/>
                <itemref idref="p2" properties="rendition:layout-reflowable"/>
                <itemref idref="p3" properties="page-spread-right"/>
                <itemref idref="p4" properties="page-spread-left"/>
              </spine>
            </package>
        """.trimIndent().toByteArray()

        val epub = buildEpub(
            mapOf(
                "META-INF/container.xml" to containerXml,
                "OEBPS/content.opf" to opf,
                "OEBPS/p1.xhtml" to "<html><body><p>Cover</p></body></html>".toByteArray(),
                "OEBPS/p2.xhtml" to "<html><body><p>Reflowable preface</p></body></html>".toByteArray(),
                "OEBPS/p3.svg" to """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 1200"><title>Map</title><text x="10" y="20">Kyiv</text></svg>""".toByteArray(),
                "OEBPS/p4.png" to minimalPng(1024, 1536),
            ),
        )

        val meta = EpubStreamingParser.parsePackage(epub)
        assertEquals(RenditionLayout.PRE_PAGINATED, meta.rendition.layout)
        assertEquals(RenditionOrientation.LANDSCAPE, meta.rendition.orientation)
        assertEquals(RenditionSpread.LANDSCAPE, meta.rendition.spread)
        assertEquals(PageProgressionDirection.RTL, meta.rendition.pageProgressionDirection)
        assertEquals(FixedViewport(1200, 1600), meta.rendition.viewport)
        assertTrue(EpubFixedLayout.hasAnyFixedLayoutPage(meta))

        assertTrue(EpubFixedLayout.isSpinePrePaginated(meta.rendition, meta.spine[0]))
        assertEquals(SpineSpreadPosition.CENTER, meta.spine[0].renditionOverride.spreadPosition)
        assertFalse(EpubFixedLayout.isSpinePrePaginated(meta.rendition, meta.spine[1]))
        assertTrue(EpubFixedLayout.isSpinePrePaginated(meta.rendition, meta.spine[2]))
        assertTrue(EpubFixedLayout.isSpinePrePaginated(meta.rendition, meta.spine[3]))
    }

    @Test
    fun parsesPositionedXhtmlWithKnownCoordinatesAndReadingOrderAccessibilityText() {
        val xhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head>
                <meta name="viewport" content="width=1000, height=1500"/>
                <style>
                  body { background-color: #faf7f0; }
                  .caption { position: absolute; left: 100px; top: 1200px; width: 800px; height: 120px; font-size: 28px; text-align: center; }
                </style>
              </head>
              <body>
                <div style="position: absolute; left: 80px; top: 120px; width: 640px; height: 90px; font-size: 42px; font-weight: bold; z-index: 2;">Title Banner</div>
                <img src="images/diagram.png" alt="Solar system diagram" style="position: absolute; left: 100px; top: 260px; width: 800px; height: 900px; z-index: 1;"/>
                <p class="caption" style="z-index: 3;">Figure 1: Orbits</p>
              </body>
            </html>
        """.trimIndent()

        val doc = EpubFixedLayout.parseFixedXhtml(xhtml, spineIndex = 1, href = "OEBPS/page2.xhtml")
        assertEquals(FixedPageKind.POSITIONED_XHTML, doc.kind)
        assertEquals(FixedViewport(1000, 1500), doc.viewport)
        assertEquals(0xFFFAF7F0.toInt(), doc.backgroundColorArgb)
        assertEquals(3, doc.elements.size)

        // Sorted by z-index: ImageBox(z=1), TextBox(z=2), TextBox(z=3)
        val img = doc.elements[0] as FixedPageElement.ImageBox
        assertEquals("OEBPS/images/diagram.png", img.entryPath)
        assertEquals(100f, img.x, 0.01f)
        assertEquals(260f, img.y, 0.01f)
        assertEquals(800f, img.width, 0.01f)
        assertEquals(900f, img.height, 0.01f)

        val title = doc.elements[1] as FixedPageElement.TextBox
        assertEquals("Title Banner", title.text)
        assertEquals(80f, title.x, 0.01f)
        assertEquals(120f, title.y, 0.01f)
        assertEquals(640f, title.width, 0.01f)
        assertEquals(90f, title.height, 0.01f)
        assertTrue(title.bold)

        val caption = doc.elements[2] as FixedPageElement.TextBox
        assertEquals("Figure 1: Orbits", caption.text)
        assertEquals(100f, caption.x, 0.01f)
        assertEquals(1200f, caption.y, 0.01f)
        assertEquals(FixedTextAlign.CENTER, caption.align)

        // Accessibility text follows top-to-bottom reading order
        assertTrue(doc.hasExtractableText)
        assertEquals("Title Banner\nSolar system diagram\nFigure 1: Orbits", doc.accessibilityText)
    }

    @Test
    fun parsesSvgAndImageOnlyFixedPagesAndDistinguishesAccessibilityText() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>SVG and Image FXL</dc:title>
                <meta property="rendition:layout">pre-paginated</meta>
              </metadata>
              <manifest>
                <item id="s1" href="page1.svg" media-type="image/svg+xml"/>
                <item id="s2" href="page2.png" media-type="image/png"/>
              </manifest>
              <spine>
                <itemref idref="s1"/>
                <itemref idref="s2"/>
              </spine>
            </package>
        """.trimIndent().toByteArray()

        val epub = buildEpub(
            mapOf(
                "META-INF/container.xml" to containerXml,
                "OEBPS/content.opf" to opf,
                "OEBPS/page1.svg" to """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 900 1200"><title>Star Chart</title><text x="20" y="40">Orion</text></svg>""".toByteArray(),
                "OEBPS/page2.png" to minimalPng(1600, 2400),
            ),
        )

        val meta = EpubStreamingParser.parsePackage(epub)
        ZipFile(epub).use { zip ->
            val svgDoc = EpubFixedLayout.parseFixedPage(zip, meta.spine[0], meta.rendition)
            assertEquals(FixedPageKind.IMAGE_OR_SVG, svgDoc.kind)
            assertEquals(FixedViewport(900, 1200), svgDoc.viewport)
            assertEquals("OEBPS/page1.svg", svgDoc.primaryImageEntryPath)
            assertTrue(svgDoc.hasExtractableText)
            assertTrue(svgDoc.accessibilityText!!.contains("Star Chart"))
            assertTrue(svgDoc.accessibilityText!!.contains("Orion"))

            val pngDoc = EpubFixedLayout.parseFixedPage(zip, meta.spine[1], meta.rendition)
            assertEquals(FixedPageKind.IMAGE_OR_SVG, pngDoc.kind)
            assertEquals(FixedViewport(1600, 2400), pngDoc.viewport)
            assertEquals("OEBPS/page2.png", pngDoc.primaryImageEntryPath)
            assertFalse(pngDoc.hasExtractableText)
            assertNull(pngDoc.accessibilityText)
        }
    }

    @Test
    fun plansTwoPageSpreadsForLtrRtlAndMixedReflowableFixedSpines() {
        val mixedSpine = listOf(
            SpineItem(0, "r0", "ch0.xhtml", "application/xhtml+xml", renditionOverride = SpineRenditionOverride(layout = RenditionLayout.REFLOWABLE)),
            SpineItem(1, "f1", "p1.xhtml", "application/xhtml+xml", renditionOverride = SpineRenditionOverride(layout = RenditionLayout.PRE_PAGINATED)),
            SpineItem(2, "f2", "p2.xhtml", "application/xhtml+xml", renditionOverride = SpineRenditionOverride(layout = RenditionLayout.PRE_PAGINATED)),
            SpineItem(3, "f3", "p3.xhtml", "application/xhtml+xml", renditionOverride = SpineRenditionOverride(layout = RenditionLayout.PRE_PAGINATED, spreadPosition = SpineSpreadPosition.CENTER)),
            SpineItem(4, "r4", "ch4.xhtml", "application/xhtml+xml", renditionOverride = SpineRenditionOverride(layout = RenditionLayout.REFLOWABLE)),
        )
        val ltrMeta = ParsedEpubMeta(
            title = "Mixed LTR", author = "A", description = "", language = "en",
            coverEntryPath = null, spine = mixedSpine, toc = emptyList(),
            rendition = RenditionMetadata(
                layout = RenditionLayout.REFLOWABLE,
                spread = RenditionSpread.LANDSCAPE,
                pageProgressionDirection = PageProgressionDirection.LTR,
            ),
        )

        // Portrait: all single pages
        val portraitSlots = EpubFixedLayout.planSpreads(ltrMeta, isLandscape = false)
        assertEquals(5, portraitSlots.size)
        assertTrue(portraitSlots.none { it.isTwoPage })

        // Landscape LTR: [0] solo reflow, [1,2] paired (left=1, right=2), [3] center solo, [4] solo reflow
        val landscapeLtr = EpubFixedLayout.planSpreads(ltrMeta, isLandscape = true)
        assertEquals(4, landscapeLtr.size)
        assertFalse(landscapeLtr[0].isTwoPage)
        assertEquals(listOf(0), landscapeLtr[0].readingOrderSpineIndices)
        assertTrue(landscapeLtr[1].isTwoPage)
        assertEquals(1, landscapeLtr[1].leftSpineIndex)
        assertEquals(2, landscapeLtr[1].rightSpineIndex)
        assertEquals(listOf(1, 2), landscapeLtr[1].readingOrderSpineIndices)
        assertFalse(landscapeLtr[2].isTwoPage)
        assertEquals(listOf(3), landscapeLtr[2].readingOrderSpineIndices)
        assertFalse(landscapeLtr[3].isTwoPage)

        // Landscape RTL: [1,2] paired with first page on right (right=1, left=2)
        val rtlMeta = ltrMeta.copy(
            rendition = ltrMeta.rendition.copy(pageProgressionDirection = PageProgressionDirection.RTL),
        )
        val landscapeRtl = EpubFixedLayout.planSpreads(rtlMeta, isLandscape = true)
        assertEquals(4, landscapeRtl.size)
        assertTrue(landscapeRtl[1].isTwoPage)
        assertEquals(2, landscapeRtl[1].leftSpineIndex)
        assertEquals(1, landscapeRtl[1].rightSpineIndex)
        assertEquals(listOf(1, 2), landscapeRtl[1].readingOrderSpineIndices)

        // Rotation anchor: spine index 2 maps back to spread 1 in landscape and spread 2 in portrait
        val landscapeAnchor = EpubFixedLayout.findSpreadForSpineIndex(landscapeRtl, 2)
        val portraitAnchor = EpubFixedLayout.findSpreadForSpineIndex(portraitSlots, 2)
        assertNotNull(landscapeAnchor)
        assertNotNull(portraitAnchor)
        assertTrue(2 in landscapeAnchor!!.readingOrderSpineIndices)
        assertEquals(listOf(2), portraitAnchor!!.readingOrderSpineIndices)
    }

    @Test
    fun boundsDecodeDimensionsAndSampleSizeForLargeFixedInputs() {
        val (singleW, singleH) = EpubFixedLayout.computeDecodeBounds(3840, 2160, isTwoPageSpread = false)
        assertTrue(singleW <= 2048 && singleH <= 2048)

        val (spreadW, spreadH) = EpubFixedLayout.computeDecodeBounds(2400, 1200, isTwoPageSpread = true)
        assertEquals(1200, spreadW)
        assertEquals(1200, spreadH)

        // 8000x10000 giant image must downsample within 4MP bound
        val sample = BoundedImageSizing.computeSampleSize(8000, 10000, spreadW, spreadH)
        assertTrue("Expected sample >= 8 for 8000x10000 input, got $sample", sample >= 8)
        val decodedPx = (8000L / sample) * (10000L / sample)
        assertTrue("Decoded pixels $decodedPx exceeded 4MP limit", decodedPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)
    }

    @Test
    fun prePaginatedXhtmlImagePageProbesNaturalRasterDimensionsWhenNoViewportMeta() {
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:fxl-raster-probe-1</dc:identifier>
                <dc:title>Aspect Fixed Layout</dc:title>
                <dc:creator>Test Author</dc:creator>
                <dc:language>en</dc:language>
                <meta property="rendition:layout">pre-paginated</meta>
              </metadata>
              <manifest>
                <item id="p1" href="page_001.xhtml" media-type="application/xhtml+xml"/>
                <item id="img1" href="images/page_001.png" media-type="image/png"/>
              </manifest>
              <spine>
                <itemref idref="p1"/>
              </spine>
            </package>
        """.trimIndent().toByteArray()

        val pageXhtml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE html>
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>Page 1</title></head>
              <body><img src="images/page_001.png" alt="Page 1"/></body>
            </html>
        """.trimIndent().toByteArray()

        val outEpub = buildEpub(
            mapOf(
                "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                "META-INF/container.xml" to containerXml,
                "OEBPS/content.opf" to opf,
                "OEBPS/page_001.xhtml" to pageXhtml,
                "OEBPS/images/page_001.png" to minimalPng(400, 600),
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(outEpub)
            assertEquals(RenditionLayout.PRE_PAGINATED, meta.rendition.layout)
            assertTrue(EpubFixedLayout.isSpinePrePaginated(meta.rendition, meta.spine[0]))
            ZipFile(outEpub).use { zip ->
                val doc = EpubFixedLayout.parseFixedPage(zip, meta.spine[0], meta.rendition)
                assertEquals(FixedPageKind.IMAGE_OR_SVG, doc.kind)
                assertEquals(FixedViewport(400, 600), doc.viewport)
                assertEquals("Page 1", doc.accessibilityText)
            }
        } finally {
            outEpub.delete()
        }
    }
}
