package com.holos.reader.epub

import com.holos.reader.tts.NarrationPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubImagesSvgGalleryFidelityTest {

    @Test
    fun parsesLocalSvgContentDocumentInSpineWithoutSpokenText() {
        val epub = buildTempEpub(
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>SVG Spine</dc:title></metadata>
                      <manifest>
                        <item id="s1" href="plates/plate1.svg" media-type="image/svg+xml"/>
                      </manifest>
                      <spine><itemref idref="s1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/plates/plate1.svg" to """
                    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 600">
                      <title>Astronomical Chart</title>
                      <desc>Constellation map with local raster underlay</desc>
                      <image href="../images/stars.png" x="0" y="0" width="800" height="600"/>
                      <circle cx="400" cy="300" r="120" stroke="#ffffff" fill="none"/>
                    </svg>
                """.trimIndent(),
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(1, meta.spine.size)
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(1, blocks.size)
            assertEquals(BlockType.IMAGE, blocks[0].type)
            assertEquals("OEBPS/plates/plate1.svg", blocks[0].imageEntryPath)
            assertEquals("Astronomical Chart. Constellation map with local raster underlay", blocks[0].text)
            assertFalse(blocks[0].isDecorativeImage)
            assertTrue("SVG content document must not produce spoken TTS blocks", NarrationPlan.spokenBlockIds(blocks).isEmpty())
        } finally {
            epub.delete()
        }
    }

    @Test
    fun svgWrapperInheritsTitleDescAriaLabelWithoutLeakingSpokenParagraphs() {
        val html = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:xlink="http://www.w3.org/1999/xlink"><body>
              <p>Before diagram.</p>
              <figure>
                <svg viewBox="0 0 500 400" aria-label="Circuit overview">
                  <title>Circuit overview</title>
                  <desc>Three-stage amplifier schematic</desc>
                  <image xlink:href="../img/circuit.png"/>
                </svg>
                <figcaption>Figure 1. Amplifier schematic</figcaption>
              </figure>
              <p>After diagram.</p>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS/text")
        // Must be: Before, IMAGE, CAPTION, After (no stray paragraphs from <title>/<desc>)
        assertEquals(listOf(BlockType.PARAGRAPH, BlockType.IMAGE, BlockType.CAPTION, BlockType.PARAGRAPH), blocks.map { it.type })
        assertEquals("OEBPS/img/circuit.png", blocks[1].imageEntryPath)
        assertEquals("Circuit overview. Three-stage amplifier schematic", blocks[1].text)
        assertEquals("Figure 1. Amplifier schematic", blocks[2].text)

        val spoken = NarrationPlan.spokenBlockIds(blocks).map { blocks[it].text }
        assertEquals(listOf("Before diagram.", "Figure 1. Amplifier schematic", "After diagram."), spoken)
    }

    @Test
    fun rejectsRemoteImageUrisAndPreservesLocalRelativeReferences() {
        val html = """
            <html><body>
              <img src="https://tracker.example/pixel.png" alt="Remote tracker"/>
              <img src="http://cdn.example/banner.jpg" alt="HTTP banner"/>
              <img src="//cdn.example/proto-rel.png" alt="Protocol relative"/>
              <img src="file:///etc/passwd" alt="File scheme"/>
              <img src="../media/diagram%201.svg#layer1" alt="Local SVG"/>
              <img src="./local.png" alt="Local PNG"/>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS/chapters")
        val imgs = blocks.filter { it.type == BlockType.IMAGE }
        assertEquals(2, imgs.size)
        assertEquals("OEBPS/media/diagram 1.svg", imgs[0].imageEntryPath)
        assertEquals("Local SVG", imgs[0].text)
        assertEquals("OEBPS/chapters/local.png", imgs[1].imageEntryPath)
        assertEquals("Local PNG", imgs[1].text)
    }

    @Test
    fun computesBoundedFiniteSvgCanvasFromViewBox() {
        val wideSpec = EpubSvgAndImageHelper.parseSvgSizeSpec(
            """<svg viewBox="-100 -50 2000 1000" width="2000px" height="1000px"></svg>"""
        )
        assertNotNull(wideSpec.viewBox)
        val vb = requireNotNull(wideSpec.viewBox)
        assertEquals(-100f, vb.minX, 0.01f)
        assertEquals(2000f, vb.width, 0.01f)

        val canvas = EpubSvgAndImageHelper.computeBoundedSvgCanvas(
            spec = wideSpec,
            maxWidthPx = 1080,
            maxHeightPx = 1920,
            maxPixels = BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS,
        )
        assertEquals(1080, canvas.width)
        assertEquals(540, canvas.height)
        assertTrue(canvas.width.toLong() * canvas.height.toLong() <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)

        // Giant zoom decode stays strictly within 4MP budget
        val hugeSample = BoundedImageSizing.computeSampleSize(
            srcWidth = 8000,
            srcHeight = 10000,
            maxWidthPx = 2048,
            maxHeightPx = 4096,
            maxPixels = BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS,
        )
        val outPx = (8000L / hugeSample) * (10000L / hugeSample)
        assertTrue("Zoomed decode $outPx must stay <= 4MP", outPx <= BoundedImageSizing.DEFAULT_MAX_ILLUSTRATION_PIXELS)
    }

    @Test
    fun parsesImageMapsFiltersRemoteAreasAndExposesGalleryRegions() {
        val html = """
            <html><body>
              <figure>
                <img src="images/campus.png" alt="Campus map" usemap="#campus-map"/>
                <figcaption>Interactive campus layout</figcaption>
              </figure>
              <map name="campus-map">
                <area shape="rect" coords="0,0,100,100" href="ch2.xhtml#library" alt="Main Library"/>
                <area shape="circle" coords="200,150,40" href="#observatory" title="Observatory"/>
                <area shape="rect" coords="10,10,20,20" href="https://evil.example/phish" alt="Blocked Remote"/>
              </map>
              <figure>
                <img src="images/missing.png" alt="Missing figure"/>
                <figcaption>Missing figure</figcaption>
              </figure>
            </body></html>
        """.trimIndent()

        val blocks = EpubStreamingParser.parseHtmlToRichBlocks(html, chapterDir = "OEBPS")
        val gallery = ReaderAccessibilitySemantics.extractGalleryItems(blocks)
        assertEquals(2, gallery.size)
        assertEquals("OEBPS/images/campus.png", gallery[0].entryPath)
        assertEquals("Interactive campus layout", gallery[0].captionText)
        assertEquals(2, gallery[0].imageMapAreas.size)
        assertEquals("Main Library", gallery[0].imageMapAreas[0].label)
        assertEquals("ch2.xhtml#library", gallery[0].imageMapAreas[0].href)
        assertEquals("Observatory", gallery[0].imageMapAreas[1].label)
        assertEquals("#observatory", gallery[0].imageMapAreas[1].href)

        // Second figure has identical alt and caption -> no duplicate speech in inline semantics or unavailable notice
        val fig2Idx = gallery[1].blockPosition
        val fig2Semantics = ReaderAccessibilitySemantics.imageSemantics(
            block = blocks[fig2Idx],
            nextBlock = blocks.getOrNull(fig2Idx + 1),
            en = true,
        )
        assertEquals("Open illustration", fig2Semantics.contentDescription)
        assertEquals(
            "Illustration unavailable. Missing figure",
            ReaderAccessibilitySemantics.unavailableImageDescription(
                altText = gallery[1].altText,
                captionText = gallery[1].captionText,
                en = true,
            ),
        )
    }

    private fun containerXml(opfPath: String) = """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun buildTempEpub(entries: Map<String, String>): File {
        val file = File.createTempFile("b11_img_svg_", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return file
    }
}
