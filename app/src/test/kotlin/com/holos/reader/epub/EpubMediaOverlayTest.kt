package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EpubMediaOverlayTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun smilClockParserHandlesAllEpub3ClockFormats() {
        assertEquals(0L, SmilClockParser.parseMs("0:00:00.000"))
        assertEquals(1250L, SmilClockParser.parseMs("0:00:01.250"))
        assertEquals(3_723_450L, SmilClockParser.parseMs("01:02:03.45"))
        assertEquals(83_500L, SmilClockParser.parseMs("01:23.5"))
        assertEquals(12_500L, SmilClockParser.parseMs("12.5s"))
        assertEquals(500L, SmilClockParser.parseMs("500ms"))
        assertEquals(120_000L, SmilClockParser.parseMs("2min"))
        assertEquals(3_600_000L, SmilClockParser.parseMs("1h"))
        assertEquals(4_200L, SmilClockParser.parseMs("4.2"))
        assertNull(SmilClockParser.parseMs("-1.0s"))
        assertNull(SmilClockParser.parseMs("00:75.0"))
        assertNull(SmilClockParser.parseMs("not-a-time"))
        assertNull(SmilClockParser.parseMs(""))
    }

    @Test
    fun opfMediaOverlayResolutionAdjacentInlineClipsNoteSkipEscapeAndSpineIsolation() {
        val epub = buildSyntheticMediaOverlayEpub(tmp.newFile("mo_fixture.epub"))
        ZipFile(epub).use { zip ->
            val meta = EpubStreamingParser.parsePackage(zip, "MO Fixture")
            assertEquals(3, meta.spine.size)
            assertEquals("mo_ch1", meta.spine[0].mediaOverlayId)
            assertEquals("OEBPS/smil/ch1.smil", meta.spine[0].mediaOverlayHref)
            assertEquals("mo_ch2", meta.spine[1].mediaOverlayId)
            assertEquals("OEBPS/smil/ch2.smil", meta.spine[1].mediaOverlayHref)
            // Third spine entry repeats ch1.xhtml with its own distinct overlay
            assertEquals("OEBPS/text/ch1.xhtml", meta.spine[2].href)
            assertEquals("mo_ch1", meta.spine[2].mediaOverlayId)

            val pkgInfo = EpubMediaOverlayParser.parsePackageOverlays(zip)
            assertTrue(pkgInfo.hasAnyOverlay)
            assertEquals(4200L, pkgInfo.durationsMsByOverlayId["mo_ch1"])
            assertEquals("-epub-media-overlay-active", pkgInfo.activeClass)
            assertEquals("Synthetic Studio Narrator", pkgInfo.narrator)

            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            val mo1 = EpubMediaOverlayParser.loadOverlayForSpine(zip, pkgInfo, 0, meta.spine[0].href)
            assertNotNull(mo1)
            mo1!!
            assertEquals(5, mo1.clips.size)

            // Adjacent clips s1 and s2 share the same <p> block with exact distinct UTF-16 spans
            val t0 = EpubMediaOverlayParser.resolveClipInChapter(mo1.clips[0], ch1, 0, meta.spine[0].href)
            val t1 = EpubMediaOverlayParser.resolveClipInChapter(mo1.clips[1], ch1, 0, meta.spine[0].href)
            assertNotNull(t0)
            assertNotNull(t1)
            assertEquals(t0!!.blockIndex, t1!!.blockIndex)
            val paraText = ch1.blocks[t0.blockIndex].text
            assertEquals("First authored sentence.", paraText.substring(t0.startOffset, t0.endOffset))
            assertEquals("Second adjacent sentence.", paraText.substring(t1.startOffset, t1.endOffset))
            assertTrue(t1.startOffset >= t0.endOffset)

            // Non-zero clipBegin and clipEnd
            assertEquals(600L, mo1.clips[1].clipBeginMs)
            assertEquals(1400L, mo1.clips[1].clipEndMs)

            // Clip 2 is inside <seq epub:type="footnote"> -> skippable and escapable
            assertTrue(mo1.clips[2].isSkippable)
            assertEquals("footnote", mo1.clips[2].escapableType)
            assertNotNull(mo1.clips[2].escapableSeqId)

            // Skipping notes advances from clip 1 directly to clip 3 (missing audio) or beyond
            assertEquals(3, EpubMediaOverlayParser.nextPlayableClipIndex(mo1.clips, 2, skipNotes = true))
            assertEquals(2, EpubMediaOverlayParser.nextPlayableClipIndex(mo1.clips, 2, skipNotes = false))

            // Escaping footnote seq lands on clip 3
            assertEquals(3, EpubMediaOverlayParser.escapeCurrentStructure(mo1.clips, 2, skipNotes = true))

            // Timeline seek resolves exact clip and intra-clip offset
            val seekHit = EpubMediaOverlayParser.findClipAtChapterPositionMs(mo1.clips, 900L, skipNotes = true)
            assertNotNull(seekHit)
            assertEquals(1, seekHit!!.first.index)
            assertEquals(300L, seekHit.second)

            // Current spine occurrence isolation: ch2 clip must NOT resolve against ch1 spine href
            val mo2 = EpubMediaOverlayParser.loadOverlayForSpine(zip, pkgInfo, 1, meta.spine[1].href)!!
            assertNull(EpubMediaOverlayParser.resolveClipInChapter(mo2.clips[0], ch1, 0, meta.spine[0].href))
            val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
            val ch2Target = EpubMediaOverlayParser.resolveClipInChapter(mo2.clips[0], ch2, 1, meta.spine[1].href)
            assertNotNull(ch2Target)
            assertEquals("Chapter Two opens cleanly.", ch2.blocks[ch2Target!!.blockIndex].text.substring(ch2Target.startOffset, ch2Target.endOffset))
        }
    }

    @Test
    fun smilParserResolvesXmlEscapedAudioAndTextHrefsWithoutDoubleDecoding() {
        val smilXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <smil xmlns="http://www.w3.org/ns/SMIL" version="3.0">
              <body>
                <seq>
                  <par id="par1">
                    <text src="Text/Ch&amp;1.xhtml#p1"/>
                    <audio src="Audio/A&amp;B.mp3" clipBegin="0s" clipEnd="2s"/>
                  </par>
                  <par id="par2">
                    <text src="Text/Ch&#38;1.xhtml#p2"/>
                    <audio src="Audio/A&#38;B.mp3" clipBegin="2s" clipEnd="4s"/>
                  </par>
                  <par id="par3">
                    <text src="Text/Ch%261.xhtml#p3"/>
                    <audio src="Audio/A%26B.mp3" clipBegin="4s" clipEnd="6s"/>
                  </par>
                  <par id="par4">
                    <text src="Text/A+B%231.xhtml#frag%234"/>
                    <audio src="Audio/A+B%231.mp3" clipBegin="0s" clipEnd="1s"/>
                  </par>
                  <par id="par5">
                    <text src="Text/Literal.xhtml#p5"/>
                    <audio src="Audio/A&amp;amp;B.mp3" clipBegin="0s" clipEnd="1s"/>
                  </par>
                </seq>
              </body>
            </smil>
        """.trimIndent()

        val doc = EpubMediaOverlayParser.parseSmil(
            smilXml = smilXml,
            smilPath = "ch1.smil",
            spineIndex = 0,
            spineHref = "Text/Ch&1.xhtml",
        )
        assertEquals(5, doc.clips.size)

        // Named entity, numeric entity, and percent-encoding all resolve to the same ZIP entry.
        assertEquals("Audio/A&B.mp3", doc.clips[0].audioPath)
        assertEquals("Text/Ch&1.xhtml", doc.clips[0].textPath)
        assertEquals("p1", doc.clips[0].textFragment)

        assertEquals("Audio/A&B.mp3", doc.clips[1].audioPath)
        assertEquals("Text/Ch&1.xhtml", doc.clips[1].textPath)
        assertEquals("p2", doc.clips[1].textFragment)

        assertEquals("Audio/A&B.mp3", doc.clips[2].audioPath)
        assertEquals("Text/Ch&1.xhtml", doc.clips[2].textPath)
        assertEquals("p3", doc.clips[2].textFragment)

        // Literal '+' and percent-encoded '#' are preserved in both path and fragment.
        assertEquals("Audio/A+B#1.mp3", doc.clips[3].audioPath)
        assertEquals("Text/A+B#1.xhtml", doc.clips[3].textPath)
        assertEquals("frag#4", doc.clips[3].textFragment)

        // Once-escaped literal entity string is decoded only once (no double decoding).
        assertEquals("Audio/A&amp;B.mp3", doc.clips[4].audioPath)
        assertEquals("p5", doc.clips[4].textFragment)
    }

    @Test
    fun playableTimelineAndSeeksAreMonotonicWithSkippedFootnotes() {
        val clips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "audio/ch1.mp3", "audio/ch1.mp3", 1_000L, 11_000L),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "audio/ch1.mp3", "audio/ch1.mp3", 11_000L, 21_000L, epubTypes = setOf("footnote"), isSkippable = true),
            MediaOverlayClip(2, "p2", "ch1.xhtml#p2", "ch1.xhtml", "p2", "audio/ch1.mp3", "audio/ch1.mp3", 21_000L, 31_000L),
        )
        val doc = MediaOverlayDocument(
            smilPath = "ch1.smil",
            spineIndex = 0,
            spineHref = "ch1.xhtml",
            clips = clips,
            declaredDurationMs = 30_000L,
        )

        // 20s playable duration when skipping middle footnote; 30s when including it.
        assertEquals(20_000L, EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotes = true))
        assertEquals(30_000L, EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotes = false))

        // Forward seeks across 0%, 50%, 95%, 100%, and out-of-range never move backwards.
        val targetsSkip = listOf(0L, 10_000L, 19_000L, 20_000L, 25_000L, 30_000L)
        var prevResolved = -1L
        for (t in targetsSkip) {
            val (clip, within) = EpubMediaOverlayParser.findClipAtChapterPositionMs(clips, t, skipNotes = true)!!
            assertFalse("Skipped footnote must not be selected", clip.isSkippable)
            val resolvedChapterPos = EpubMediaOverlayParser.computeChapterPositionMs(
                clips,
                clip.index,
                clip.clipBeginMs + within,
                skipNotes = true,
            )
            assertTrue("Seek to $t moved backwards ($resolvedChapterPos < $prevResolved)", resolvedChapterPos >= prevResolved)
            prevResolved = resolvedChapterPos
        }
        assertEquals(20_000L, prevResolved)

        // Without skipping, exact 30s maps to end of clip 2 (30_000ms), not start of clip 2 (20_000ms).
        val (endClip, endWithin) = EpubMediaOverlayParser.findClipAtChapterPositionMs(clips, 30_000L, skipNotes = false)!!
        assertEquals(2, endClip.index)
        assertEquals(10_000L, endWithin)
        assertEquals(
            30_000L,
            EpubMediaOverlayParser.computeChapterPositionMs(clips, endClip.index, endClip.clipBeginMs + endWithin, skipNotes = false),
        )

        // Trailing skipped footnote: 100% clamps to end of last non-skipped clip (clip 0).
        val trailingNoteClips = listOf(
            MediaOverlayClip(0, "p0", "ch1.xhtml#p0", "ch1.xhtml", "p0", "audio/ch1.mp3", "audio/ch1.mp3", 0L, 10_000L),
            MediaOverlayClip(1, "p1", "ch1.xhtml#p1", "ch1.xhtml", "p1", "audio/ch1.mp3", "audio/ch1.mp3", 10_000L, 20_000L, epubTypes = setOf("footnote"), isSkippable = true),
        )
        val (lastClip, lastWithin) = EpubMediaOverlayParser.findClipAtChapterPositionMs(trailingNoteClips, 15_000L, skipNotes = true)!!
        assertEquals(0, lastClip.index)
        assertEquals(10_000L, lastWithin)
    }

    companion object {
        fun synthPcmWav(durationMs: Int, freqHz: Double = 440.0, sampleRate: Int = 16000): ByteArray {
            val numSamples = (sampleRate * durationMs) / 1000
            val dataSize = numSamples * 2
            val out = ByteArrayOutputStream(44 + dataSize)
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt(36 + dataSize)
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)
            hdr.putShort(1) // PCM
            hdr.putShort(1) // mono
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * 2)
            hdr.putShort(2)
            hdr.putShort(16)
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataSize)
            out.write(hdr.array())

            val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until numSamples) {
                val sample = (kotlin.math.sin(2.0 * Math.PI * freqHz * i / sampleRate) * 6000.0).toInt().toShort()
                pcm.putShort(sample)
            }
            out.write(pcm.array())
            return out.toByteArray()
        }

        fun buildSyntheticMediaOverlayEpub(dest: File): File {
            val wavCh1 = synthPcmWav(3000, freqHz = 440.0)
            val wavCh2 = synthPcmWav(1500, freqHz = 523.25)

            val containerXml = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""

            val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:c04:media-overlay-fixture</dc:identifier>
    <dc:title>Media Overlay Qualification Book</dc:title>
    <dc:creator>Holos QA</dc:creator>
    <dc:language>en</dc:language>
    <meta property="media:duration" refines="#mo_ch1">0:00:04.200</meta>
    <meta property="media:duration" refines="#mo_ch2">0:00:01.400</meta>
    <meta property="media:duration">0:00:05.600</meta>
    <meta property="media:active-class">-epub-media-overlay-active</meta>
    <meta property="media:narrator">Synthetic Studio Narrator</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml" media-overlay="mo_ch1"/>
    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml" media-overlay="mo_ch2"/>
    <item id="mo_ch1" href="smil/ch1.smil" media-type="application/smil+xml"/>
    <item id="mo_ch2" href="smil/ch2.smil" media-type="application/smil+xml"/>
    <item id="aud1" href="audio/ch1.wav" media-type="audio/wav"/>
    <item id="aud2" href="audio/ch2.wav" media-type="audio/wav"/>
  </manifest>
  <spine>
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
    <itemref idref="ch1"/>
  </spine>
</package>"""

            val navXhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <nav epub:type="toc">
    <ol>
      <li><a href="text/ch1.xhtml">Chapter One</a></li>
      <li><a href="text/ch2.xhtml">Chapter Two</a></li>
    </ol>
  </nav>
</body>
</html>"""

            val ch1Xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <h1 id="ch1_h1">Chapter One</h1>
  <p id="p1"><span id="s1">First authored sentence.</span> <span id="s2">Second adjacent sentence.</span> <a id="nr1" epub:type="noteref" href="#fn1">1</a></p>
  <aside id="fn1" epub:type="footnote"><p><span id="fn1_s1">Author footnote text.</span> <a href="#nr1">↩</a></p></aside>
  <p id="p2"><span id="s3">Missing audio fallback sentence.</span></p>
  <p id="p3"><span id="s4">Final verified chapter one sentence.</span></p>
</body>
</html>"""

            val ch2Xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<body>
  <h1 id="ch2_h1">Chapter Two</h1>
  <p id="c2_p1"><span id="c2_s1">Chapter Two opens cleanly.</span></p>
</body>
</html>"""

            val ch1Smil = """<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" xmlns:epub="http://www.idpf.org/2007/ops" version="3.0">
  <body>
    <seq id="seq_main">
      <par id="par_s1">
        <text src="../text/ch1.xhtml#s1"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.600"/>
      </par>
      <par id="par_s2">
        <text src="../text/ch1.xhtml#s2"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:00.600" clipEnd="0:00:01.400"/>
      </par>
      <seq id="seq_fn1" epub:type="footnote">
        <par id="par_fn1">
          <text src="../text/ch1.xhtml#fn1_s1"/>
          <audio src="../audio/ch1.wav" clipBegin="0:00:01.400" clipEnd="0:00:02.000"/>
        </par>
      </seq>
      <par id="par_missing">
        <text src="../text/ch1.xhtml#s3"/>
        <audio src="../audio/missing_clip.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.500"/>
      </par>
      <par id="par_s4">
        <text src="../text/ch1.xhtml#s4"/>
        <audio src="../audio/ch1.wav" clipBegin="0:00:02.000" clipEnd="0:00:02.800"/>
      </par>
    </seq>
  </body>
</smil>"""

            val ch2Smil = """<?xml version="1.0" encoding="UTF-8"?>
<smil xmlns="http://www.w3.org/ns/SMIL" version="3.0">
  <body>
    <seq id="seq_ch2">
      <par id="par_c2_s1">
        <text src="../text/ch2.xhtml#c2_s1"/>
        <audio src="../audio/ch2.wav" clipBegin="0:00:00.200" clipEnd="0:00:01.200"/>
      </par>
    </seq>
  </body>
</smil>"""

            ZipOutputStream(FileOutputStream(dest)).use { zos ->
                val mtBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mtEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mtBytes.size.toLong()
                    compressedSize = mtBytes.size.toLong()
                    crc = CRC32().apply { update(mtBytes) }.value
                }
                zos.putNextEntry(mtEntry)
                zos.write(mtBytes)
                zos.closeEntry()

                fun putText(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                fun putBytes(name: String, data: ByteArray) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(data)
                    zos.closeEntry()
                }

                putText("META-INF/container.xml", containerXml)
                putText("OEBPS/content.opf", opfXml)
                putText("OEBPS/nav.xhtml", navXhtml)
                putText("OEBPS/text/ch1.xhtml", ch1Xhtml)
                putText("OEBPS/text/ch2.xhtml", ch2Xhtml)
                putText("OEBPS/smil/ch1.smil", ch1Smil)
                putText("OEBPS/smil/ch2.smil", ch2Smil)
                putBytes("OEBPS/audio/ch1.wav", wavCh1)
                putBytes("OEBPS/audio/ch2.wav", wavCh2)
            }
            return dest
        }
    }

    @Test
    fun r740_decodesUtf16BomSmilXml() {
        val xml = "<smil><body/></smil>"
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + xml.toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + xml.toByteArray(Charsets.UTF_16BE)
        val u8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + xml.toByteArray(Charsets.UTF_8)
        assertEquals(xml, EpubMediaOverlayParser.decodeXmlBytes(le))
        assertEquals(xml, EpubMediaOverlayParser.decodeXmlBytes(be))
        assertEquals(xml, EpubMediaOverlayParser.decodeXmlBytes(u8))
    }

    @Test
    fun r808_honorsAlternatePrefixForEpubOpsNamespace() {
        val smil = """
            <smil xmlns="http://www.w3.org/ns/SMIL" xmlns:pub="http://www.idpf.org/2007/ops">
              <body>
                <par id="p1"><text src="ch1.xhtml#a"/><audio src="ch1.mp3" clipBegin="0s" clipEnd="10s"/></par>
                <par id="p2" pub:type="footnote"><text src="ch1.xhtml#b"/><audio src="ch1.mp3" clipBegin="10s" clipEnd="20s"/></par>
                <seq id="s1" pub:type="other" xmlns:pub="https://example.org/other">
                  <par id="p3" pub:type="footnote"><text src="ch1.xhtml#c"/><audio src="ch1.mp3" clipBegin="20s" clipEnd="30s"/></par>
                </seq>
              </body>
            </smil>
        """.trimIndent()
        val doc = EpubMediaOverlayParser.parseSmil(smil, "OEBPS/ch1.smil", 0, "OEBPS/ch1.xhtml")
        assertEquals(false, doc.clips[0].isSkippable)
        assertEquals(true, doc.clips[1].isSkippable)
        assertEquals(false, doc.clips[2].isSkippable)
    }
}
