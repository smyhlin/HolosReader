package com.holos.reader.audiobook

import com.holos.reader.tts.Mp4M4bMetadata
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

class Wave2AudiobookMp3M4bRegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Build a valid MPEG1 Layer III frame with given bitrate index & 44100 Hz (srIdx=0), mono (channelMode=3)
    private fun mpeg1L3Frame(bitrateIdx: Int): ByteArray {
        val bitrates = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        val kbps = bitrates[bitrateIdx]
        val size = (144 * kbps * 1000) / 44100
        val frame = ByteArray(size)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte() // MPEG1, Layer III, no CRC
        frame[2] = ((bitrateIdx shl 4) or 0x00).toByte() // 44100 Hz, no padding
        frame[3] = 0xC0.toByte() // mono
        return frame
    }

    private fun syncsafe(v: Int): ByteArray = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(),
        ((v ushr 14) and 0x7F).toByte(),
        ((v ushr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte(),
    )

    private fun be32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private fun id3Frame(id: String, payload: ByteArray, version: Int = 4, flags: ByteArray = byteArrayOf(0, 0)): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(if (version == 4) syncsafe(payload.size) else be32(payload.size))
        out.write(flags)
        out.write(payload)
        return out.toByteArray()
    }

    private fun id3Tag(frames: List<ByteArray>, version: Int = 4): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(version)
        out.write(0)
        out.write(0)
        out.write(syncsafe(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun chapPayload(id: String, startMs: Int, endMs: Int, title: String, version: Int = 4): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(be32(startMs))
        out.write(be32(endMs))
        out.write(be32(-1)) // 0xFFFFFFFF
        out.write(be32(-1))
        val tit2Payload = byteArrayOf(3) + title.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        out.write(id3Frame("TIT2", tit2Payload, version = version))
        return out.toByteArray()
    }

    private fun ctocPayload(id: String, flags: Int, children: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(flags)
        out.write(children.size)
        for (c in children) {
            out.write(c.toByteArray(Charsets.ISO_8859_1))
            out.write(0)
        }
        return out.toByteArray()
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be32(8 + payload.size))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun r814_vbrMp3WithoutXingWalksFramesAccurately() {
        // 1 frame at 192 kbps (idx 11) + 229 frames at 32 kbps (idx 1) = 230 frames (~6.008 s)
        val baos = ByteArrayOutputStream()
        baos.write(mpeg1L3Frame(11))
        repeat(229) { baos.write(mpeg1L3Frame(1)) }
        val bytes = baos.toByteArray()
        val dur = Mp3Id3Metadata.estimateDurationFromStream(bytes.inputStream(), bytes.size.toLong())
        val expectedMs = (230L * 1152L * 1000L) / 44100L // 6008 ms
        assertTrue("Expected VBR duration near ${expectedMs}ms, got ${dur}ms", kotlin.math.abs(dur - expectedMs) < 100L)
    }

    @Test
    fun r838_nestedId3CtocExpandsInOrderWithCycleGuard() {
        val chapA = id3Frame("CHAP", chapPayload("A", 0, 10_000, "A", 3), version = 3)
        val chapB = id3Frame("CHAP", chapPayload("B", 10_000, 20_000, "B", 3), version = 3)
        val chapC = id3Frame("CHAP", chapPayload("C", 20_000, 30_000, "C", 3), version = 3)
        val rootCtoc = id3Frame("CTOC", ctocPayload("root", 0x03, listOf("part", "C")), version = 3)
        val partCtoc = id3Frame("CTOC", ctocPayload("part", 0x01, listOf("A", "B", "root")), version = 3) // includes cycle back to root
        val mp3 = tmp.newFile("nested_ctoc.mp3")
        mp3.writeBytes(id3Tag(listOf(chapA, chapB, chapC, rootCtoc, partCtoc), version = 3) + mpeg1L3Frame(7))

        val parsed = Mp3Id3Metadata.readMetadata(mp3)
        assertEquals(listOf("A", "B", "C"), parsed.chapters.map { it.title })
    }

    @Test
    fun r839_quickTimeChapterTrackParsedWhenNoNeroChpl() {
        // Build minimal MP4 with audio trak (tref/chap -> track 2) + chapter trak (track 2) with 3 QT text samples
        val chapTexts = listOf("Part 1", "Part 2", "Part 3")
        val sampleBlobs = chapTexts.map { t ->
            val utf8 = t.toByteArray(Charsets.UTF_8)
            byteArrayOf(((utf8.size ushr 8) and 0xFF).toByte(), (utf8.size and 0xFF).toByte()) + utf8
        }
        val mdatPayload = ByteArrayOutputStream().apply { sampleBlobs.forEach { write(it) } }.toByteArray()
        val ftyp = mp4Box("ftyp", "M4B \u0000\u0000\u0000\u0000M4B isom".toByteArray(Charsets.US_ASCII))
        val mdatOffset = ftyp.size + 8 // mdat starts right after ftyp; we'll place moov after mdat!

        val tkhdAudio = ByteArray(84).also { ByteBuffer.wrap(it).putInt(12, 1) }
        val chapRef = mp4Box("chap", be32(2))
        val tref = mp4Box("tref", chapRef)
        val audioTrak = mp4Box("trak", mp4Box("tkhd", tkhdAudio) + tref)

        val tkhdChap = ByteArray(84).also { ByteBuffer.wrap(it).putInt(12, 2) }
        val mdhdChap = ByteArray(24).also {
            val bb = ByteBuffer.wrap(it)
            bb.putInt(12, 1000) // timescale 1000
            bb.putInt(16, 30_000)
        }
        val stts = ByteArrayOutputStream().apply {
            write(be32(0)); write(be32(1)); write(be32(3)); write(be32(10_000))
        }.toByteArray()
        val stsz = ByteArrayOutputStream().apply {
            write(be32(0)); write(be32(0)); write(be32(3))
            sampleBlobs.forEach { write(be32(it.size)) }
        }.toByteArray()
        val stsc = ByteArrayOutputStream().apply {
            write(be32(0)); write(be32(1)); write(be32(1)); write(be32(3)); write(be32(1))
        }.toByteArray()
        val stco = ByteArrayOutputStream().apply {
            write(be32(0)); write(be32(1)); write(be32(mdatOffset))
        }.toByteArray()
        val stbl = mp4Box("stbl", mp4Box("stts", stts) + mp4Box("stsz", stsz) + mp4Box("stsc", stsc) + mp4Box("stco", stco))
        val minf = mp4Box("minf", stbl)
        val mdia = mp4Box("mdia", mp4Box("mdhd", mdhdChap) + minf)
        val chapTrak = mp4Box("trak", mp4Box("tkhd", tkhdChap) + mdia)

        val mvhd = ByteArray(100).also {
            val bb = ByteBuffer.wrap(it)
            bb.putInt(12, 1000)
            bb.putInt(16, 30_000)
        }
        val moov = mp4Box("moov", mp4Box("mvhd", mvhd) + audioTrak + chapTrak)
        val mdat = mp4Box("mdat", mdatPayload)

        val m4b = tmp.newFile("qt_only.m4b")
        m4b.writeBytes(ftyp + mdat + moov)

        val parsed = Mp4M4bMetadata.readMetadata(m4b)
        assertEquals(3, parsed.chapters.size)
        assertEquals(listOf("Part 1", "Part 2", "Part 3"), parsed.chapters.map { it.title })
        assertEquals(listOf(0L, 10_000L, 20_000L), parsed.chapters.map { it.startTime100ns / 10_000L })
    }

    @Test
    fun r858_id3v24ChapDataLengthIndicatorAndUnsyncDecoded() {
        val rawA = chapPayload("idA", 0, 3_000, "Section A", version = 4)
        val rawB = chapPayload("idB", 3_000, 6_000, "Section B", version = 4)

        // Data length indicator (flag 0x01)
        val dliA = id3Frame("CHAP", syncsafe(rawA.size) + rawA, version = 4, flags = byteArrayOf(0, 0x01))
        val dliB = id3Frame("CHAP", syncsafe(rawB.size) + rawB, version = 4, flags = byteArrayOf(0, 0x01))
        val mp3Dli = tmp.newFile("dli.mp3")
        mp3Dli.writeBytes(id3Tag(listOf(dliA, dliB), version = 4) + mpeg1L3Frame(7))
        val parsedDli = Mp3Id3Metadata.readMetadata(mp3Dli)
        assertEquals(listOf("Section A", "Section B"), parsedDli.chapters.map { it.title })
        assertEquals(listOf(0L, 3_000L), parsedDli.chapters.map { it.startMs })

        // Unsynchronisation (0x02) + Data length indicator (0x01) = 0x03
        fun unsync(b: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (byte in b) {
                out.write(byte.toInt() and 0xFF)
                if ((byte.toInt() and 0xFF) == 0xFF) out.write(0x00)
            }
            return out.toByteArray()
        }
        val bothA = id3Frame("CHAP", unsync(syncsafe(rawA.size) + rawA), version = 4, flags = byteArrayOf(0, 0x03))
        val bothB = id3Frame("CHAP", unsync(syncsafe(rawB.size) + rawB), version = 4, flags = byteArrayOf(0, 0x03))
        val mp3Both = tmp.newFile("both_flags.mp3")
        mp3Both.writeBytes(id3Tag(listOf(bothA, bothB), version = 4) + mpeg1L3Frame(7))
        val parsedBoth = Mp3Id3Metadata.readMetadata(mp3Both)
        assertEquals(listOf("Section A", "Section B"), parsedBoth.chapters.map { it.title })
        assertEquals(listOf(0L, 3_000L), parsedBoth.chapters.map { it.startMs })
    }

    @Test
    fun r865_mp4WriteMetadataStopsImmediatelyWhenCancelled() {
        val ftyp = mp4Box("ftyp", "isom\u0000\u0000\u0000\u0000isom".toByteArray(Charsets.US_ASCII))
        val mvhd = ByteArray(100).also { ByteBuffer.wrap(it).putInt(12, 1000); ByteBuffer.wrap(it).putInt(16, 1000) }
        val moov = mp4Box("moov", mp4Box("mvhd", mvhd))
        val mdat = mp4Box("mdat", ByteArray(256))
        val input = tmp.newFile("in.mp4").apply { writeBytes(ftyp + moov + mdat) }
        val output = tmp.newFile("out.m4b")
        val cancelled = AtomicBoolean(true)
        Mp4M4bMetadata.writeMetadata(
            inputMp4 = input,
            outputM4b = output,
            spec = Mp4M4bMetadata.MetadataSpec(title = "T", artist = "A", album = "Al", comment = "C", encoder = "E", chapters = emptyList(), freeformTags = emptyMap()),
            cancelled = cancelled,
        )
        assertEquals("Cancelled writeMetadata must not write full output", 0L, output.length())
    }

    @Test
    fun r870_mp3PrefersTaggedFrontCoverOverEarlierBackCover() {
        fun apic(picType: Int, mime: String, imgBytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(0) // ISO-8859-1
            out.write(mime.toByteArray(Charsets.ISO_8859_1))
            out.write(0)
            out.write(picType)
            out.write(0) // empty description
            out.write(imgBytes)
            return id3Frame("APIC", out.toByteArray(), version = 3)
        }
        val backBytes = byteArrayOf(1, 2, 3, 4)
        val frontBytes = byteArrayOf(9, 8, 7, 6, 5)
        val mp3 = tmp.newFile("covers.mp3")
        mp3.writeBytes(id3Tag(listOf(apic(4, "image/png", backBytes), apic(3, "image/png", frontBytes)), version = 3) + mpeg1L3Frame(7))

        val parsed = Mp3Id3Metadata.readMetadata(mp3)
        assertNotNull(parsed.coverArtBytes)
        assertArrayEquals(frontBytes, parsed.coverArtBytes)
        assertEquals("image/png", parsed.coverArtMimeType)
    }

    @Test
    fun r874_fragmentedM4bWithZeroMvhdDurationComputesMoofDuration() {
        val ftyp = mp4Box("ftyp", "M4B \u0000\u0000\u0000\u0000M4B isom".toByteArray(Charsets.US_ASCII))
        val mvhd = ByteArray(100).also {
            val bb = ByteBuffer.wrap(it)
            bb.putInt(12, 1000)
            bb.putInt(16, 0) // fragmented: mvhd duration == 0
        }
        val tkhd = ByteArray(84).also { ByteBuffer.wrap(it).putInt(12, 1) }
        val mdhd = ByteArray(24).also { ByteBuffer.wrap(it).putInt(12, 24_000) }
        val hdlr = ByteArray(12).also { "soun".toByteArray(Charsets.US_ASCII).copyInto(it, 8) }
        val trak = mp4Box("trak", mp4Box("tkhd", tkhd) + mp4Box("mdia", mp4Box("mdhd", mdhd) + mp4Box("hdlr", hdlr)))
        val moov = mp4Box("moov", mp4Box("mvhd", mvhd) + trak)

        // One moof with traf: tfhd (track 1, default_sample_duration=1024), trun (282 samples -> 282*1024/24000 = 12.032 s)
        val tfhd = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0x08)) // flags = default-sample-duration-present
            write(be32(1))
            write(be32(1024))
        }.toByteArray()
        val trun = ByteArrayOutputStream().apply {
            write(be32(0)) // flags = 0
            write(be32(282)) // sample count
        }.toByteArray()
        val moof = mp4Box("moof", mp4Box("traf", mp4Box("tfhd", tfhd) + mp4Box("trun", trun)))
        val mdat = mp4Box("mdat", ByteArray(64))

        val m4b = tmp.newFile("frag.m4b")
        m4b.writeBytes(ftyp + moov + moof + mdat)

        val parsed = Mp4M4bMetadata.readMetadata(m4b)
        assertNotNull(parsed.durationMs)
        assertTrue("Expected ~12032ms from moof/trun, got ${parsed.durationMs}", parsed.durationMs!! in 11_900L..12_200L)
    }

    @Test
    fun r875_multiValueId3v24Tpe1JoinedAndOpfWellFormedXml() {
        val tpe1Payload = byteArrayOf(3) + "Alice\u0000Bob".toByteArray(Charsets.UTF_8)
        val tpe1 = id3Frame("TPE1", tpe1Payload, version = 4)
        val mp3 = tmp.newFile("multi_artist.mp3")
        mp3.writeBytes(id3Tag(listOf(tpe1), version = 4) + mpeg1L3Frame(7))

        val epub = tmp.newFile("multi_artist.epub")
        LocalAudiobookImporter.packageMp3ToEpub(mp3, "sha256", "multi_artist.mp3", epub)
        val manifest = LocalAudiobookImporter.readManifest(epub)!!
        assertEquals("Alice, Bob", manifest.author)
        assertFalse(manifest.author.contains('\u0000'))

        // Verify OEBPS/content.opf parses cleanly with standard XML parser
        ZipFile(epub).use { zip ->
            val opfEntry = zip.getEntry("OEBPS/content.opf")
            assertNotNull(opfEntry)
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(zip.getInputStream(opfEntry))
            assertNotNull(doc.documentElement)
        }
    }
}
