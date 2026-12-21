package com.holos.reader.audiobook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Wave2AudiobookZipRegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makePcmWav(durationSec: Int, sampleRate: Int = 8000, unknownDataLen: Boolean = false, oddMetaChunk: Boolean = false): ByteArray {
        val dataBytes = durationSec * sampleRate * 2 // 16-bit mono
        val baos = ByteArrayOutputStream()
        fun putU32LE(v: Long) {
            baos.write((v and 0xFF).toInt())
            baos.write(((v ushr 8) and 0xFF).toInt())
            baos.write(((v ushr 16) and 0xFF).toInt())
            baos.write(((v ushr 24) and 0xFF).toInt())
        }
        fun putU16LE(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
        }
        baos.write("RIFF".toByteArray(Charsets.US_ASCII))
        putU32LE(if (unknownDataLen) 0xFFFFFFFFL else (36L + dataBytes))
        baos.write("WAVE".toByteArray(Charsets.US_ASCII))
        baos.write("fmt ".toByteArray(Charsets.US_ASCII))
        putU32LE(16L)
        putU16LE(1) // PCM
        putU16LE(1) // mono
        putU32LE(sampleRate.toLong())
        putU32LE((sampleRate * 2).toLong()) // byteRate
        putU16LE(2) // blockAlign
        putU16LE(16) // bitsPerSample
        if (oddMetaChunk) {
            baos.write("JUNK".toByteArray(Charsets.US_ASCII))
            putU32LE(3L) // odd length -> 1 pad byte
            baos.write(byteArrayOf(1, 2, 3, 0))
        }
        baos.write("data".toByteArray(Charsets.US_ASCII))
        putU32LE(if (unknownDataLen) 0xFFFFFFFFL else dataBytes.toLong())
        baos.write(ByteArray(dataBytes))
        return baos.toByteArray()
    }

    private fun makeMinimalM4a(durationSec: Int, timescale: Int = 1000): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeBox(type: String, payload: ByteArray) {
            val len = 8 + payload.size
            val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(len)
            bb.put(type.toByteArray(Charsets.US_ASCII))
            out.write(bb.array())
            out.write(payload)
        }
        writeBox("ftyp", "M4A \u0000\u0000\u0000\u0000M4A isom".toByteArray(Charsets.US_ASCII))
        val mvhd = ByteBuffer.allocate(100).order(ByteOrder.BIG_ENDIAN)
        mvhd.put(0) // version 0
        mvhd.put(byteArrayOf(0, 0, 0))
        mvhd.putInt(0) // creation
        mvhd.putInt(0) // mod
        mvhd.putInt(timescale)
        mvhd.putInt(durationSec * timescale)
        val mvhdBox = ByteArrayOutputStream()
        run {
            val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(8 + mvhd.capacity())
            bb.put("mvhd".toByteArray(Charsets.US_ASCII))
            mvhdBox.write(bb.array())
            mvhdBox.write(mvhd.array())
        }
        writeBox("moov", mvhdBox.toByteArray())
        writeBox("mdat", ByteArray(32))
        return out.toByteArray()
    }

    private fun makeZip(entries: List<Pair<String, ByteArray>>): File {
        val f = tmp.newFile("book_${System.nanoTime()}.zip")
        ZipOutputStream(FileOutputStream(f)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return f
    }

    @Test
    fun r813_relativeSeekOnM4aAndUnknownDurationTracks() {
        // 1. M4A ZIP gets probed durations so +30s and -15s are exact
        val m4a = makeMinimalM4a(60)
        val zip = makeZip(listOf("01.m4a" to m4a, "02.m4a" to m4a, "03.m4a" to m4a))
        val out = tmp.newFile("r813.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "m4a.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        assertEquals(listOf(60_000L, 60_000L, 60_000L), manifest.tracks.map { it.durationMs })

        val fwd = AudiobookTimeline.resolveRelativeSeekTarget(manifest, 0, 0L, +30_000L)!!
        assertEquals(0, fwd.trackIndex)
        assertEquals(30_000L, fwd.trackLocalMs)

        val back = AudiobookTimeline.resolveRelativeSeekTarget(manifest, 2, 5_000L, -15_000L)!!
        assertEquals(1, back.trackIndex)
        assertEquals(50_000L, back.trackLocalMs)

        // 2. Truly unknown durations (0ms): -15s at 5s of track 2 must NOT jump to track 0
        val unknownManifest = manifest.copy(
            totalDurationMs = 0L,
            tracks = manifest.tracks.map { it.copy(durationMs = 0L) },
        )
        val fwdUnk = AudiobookTimeline.resolveRelativeSeekTarget(unknownManifest, 0, 0L, +30_000L)!!
        assertEquals(0, fwdUnk.trackIndex)
        assertEquals(30_000L, fwdUnk.trackLocalMs)

        val backUnk = AudiobookTimeline.resolveRelativeSeekTarget(unknownManifest, 2, 5_000L, -15_000L)!!
        assertEquals(2, backUnk.trackIndex)
        assertEquals(0L, backUnk.trackLocalMs)
    }

    @Test
    fun r819_twoThousandChapterMarkersRoundTripCleanly() {
        val wav = makePcmWav(10)
        val tocItems = (0 until 2000).joinToString(",") { i ->
            """{"title":"Part $i","href":"a.wav#t=${i % 10}"}"""
        }
        val manifestJson = """{"name":"Guide","readingOrder":[{"url":"a.wav","duration":2010}],"toc":[$tocItems]}"""
        val zip = makeZip(listOf("manifest.json" to manifestJson.toByteArray(Charsets.UTF_8), "a.wav" to wav))
        val out = tmp.newFile("r819.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "big.zip", out)
        val reloaded = LocalAudiobookImporter.readManifest(out)
        assertNotNull("Expected 2000-chapter manifest to reload cleanly", reloaded)
        assertEquals(2000, reloaded!!.chapters.size)
        assertEquals("Part 1999", reloaded.chapters.last().title)
    }

    @Test
    fun r820_explicitNptOffsetsParsedCorrectly() {
        assertEquals(30_000L, W3cAudiobookManifestParser.parseMediaFragmentStartMs("t=npt:30"))
        assertEquals(30_000L, W3cAudiobookManifestParser.parseMediaFragmentStartMs("t=npt:00:00:30"))
        assertEquals(30_500L, W3cAudiobookManifestParser.parseMediaFragmentStartMs("t=npt:30.5,45"))
        assertEquals(30_000L, W3cAudiobookManifestParser.parseMediaFragmentStartMs("t=30"))
        assertEquals(30_000L, W3cAudiobookManifestParser.parseMediaFragmentStartMs("t=00:00:30"))

        val wav = makePcmWav(60)
        val json = """{"name":"Guide","readingOrder":[{"url":"a.wav","duration":60}],"toc":[{"title":"Part 0","href":"a.wav#t=0"},{"title":"Part 1","href":"a.wav#t=npt:30"}]}"""
        val zip = makeZip(listOf("manifest.json" to json.toByteArray(Charsets.UTF_8), "a.wav" to wav))
        val out = tmp.newFile("r820.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "npt.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        val target = AudiobookTimeline.resolveChapterTarget(manifest, 1)!!
        assertEquals(30_000L, target.trackLocalMs)
        assertEquals(30_000L, target.globalPositionMs)
    }

    @Test
    fun r821_emojiWithPercentEscapeResolvedWithoutMissingTrack() {
        val wav = makePcmWav(10)
        val json = """{"name":"Guide","readingOrder":[{"url":"🎧%20One.wav","duration":10},{"url":"b.wav","duration":10}],"toc":[{"title":"Part 0","href":"🎧%20One.wav#t=3"},{"title":"Part 1","href":"b.wav"}]}"""
        val zip = makeZip(listOf(
            "manifest.json" to json.toByteArray(Charsets.UTF_8),
            "🎧 One.wav" to wav,
            "b.wav" to wav,
        ))
        val out = tmp.newFile("r821.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "emoji.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        assertTrue("Unexpected warnings: ${manifest.metadataWarnings}", manifest.metadataWarnings.none { it.startsWith("missing_") })
        val target = AudiobookTimeline.resolveChapterTarget(manifest, 0)!!
        assertEquals(0, target.trackIndex)
        assertEquals(3_000L, target.trackLocalMs)
        assertFalse(target.skippedMissingTrack)
    }

    @Test
    fun r840_rootManifestPreferredOverEarlierNestedManifest() {
        val preview = makePcmWav(1)
        val full = makePcmWav(2)
        val nestedManifest = """{"name":"Preview","readingOrder":["preview.wav"]}""".toByteArray(Charsets.UTF_8)
        val rootManifest = """{"name":"Full book","readingOrder":[{"url":"track.wav","duration":"PT2S"}]}""".toByteArray(Charsets.UTF_8)
        val zip = makeZip(listOf(
            "assets/manifest.json" to nestedManifest,
            "assets/preview.wav" to preview,
            "publication.json" to rootManifest,
            "track.wav" to full,
        ))
        val out = tmp.newFile("r840.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "nested_first.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        assertEquals("Full book", manifest.title)
        assertEquals(1, manifest.tracks.size)
        assertEquals("track.wav", manifest.tracks[0].fileName)
    }

    @Test
    fun r841_leadingDotSlashEntriesDetectedAndPackaged() {
        val wav = makePcmWav(2)
        val rootManifest = """{"name":"Full book","readingOrder":[{"url":"track.wav","duration":"PT2S"}]}""".toByteArray(Charsets.UTF_8)

        val zip1 = makeZip(listOf("./publication.json" to rootManifest, "./track.wav" to wav))
        assertTrue(LocalAudiobookImporter.looksLikeAudiobookZip(zip1))
        val out1 = tmp.newFile("r841_1.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip1, "sha256", "dotslash.zip", out1)
        assertEquals("Full book", LocalAudiobookImporter.readManifest(out1)!!.title)

        val zip2 = makeZip(listOf("./track.wav" to wav))
        assertTrue(LocalAudiobookImporter.looksLikeAudiobookZip(zip2))
        val out2 = tmp.newFile("r841_2.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip2, "sha256", "plain_dotslash.zip", out2)
        assertEquals(1, LocalAudiobookImporter.readManifest(out2)!!.tracks.size)

        // Duplicate normalized key collision rejected explicitly
        val dupZip = makeZip(listOf("track.wav" to wav, "./track.wav" to wav))
        var threw = false
        try {
            LocalAudiobookImporter.packageZipAudiobookToEpub(dupZip, "sha256", "dup.zip", tmp.newFile("r841_dup.epub"))
        } catch (_: AudiobookImportException) {
            threw = true
        }
        assertTrue("Expected duplicate normalized entry error", threw)
    }

    @Test
    fun r866_sharedStartSectionAndChildNavigation() {
        val wav = makePcmWav(30)
        val json = """{
          "name": "Book",
          "readingOrder": [{"url":"tone.wav","duration":30}],
          "toc": [
            {"title":"Intro","href":"tone.wav#t=0"},
            {"title":"Part","href":"tone.wav#t=10","children":[
              {"title":"Child","href":"tone.wav#t=10"}
            ]},
            {"title":"Outro","href":"tone.wav#t=20"}
          ]
        }"""
        val zip = makeZip(listOf("manifest.json" to json.toByteArray(Charsets.UTF_8), "tone.wav" to wav))
        val out = tmp.newFile("r866.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "shared.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!

        // Previous from Child (idx 2, 10s) skips Part (idx 1, 10s) -> Intro (idx 0, 0s)
        val prev = AudiobookTimeline.resolveDirectionalChapterTarget(manifest, 2, -1)!!
        assertEquals(0, prev.chapterIndex)
        assertEquals(0L, prev.trackLocalMs)

        // Next from Part (idx 1, 10s) skips Child (idx 2, 10s) -> Outro (idx 3, 20s)
        val next = AudiobookTimeline.resolveDirectionalChapterTarget(manifest, 1, +1)!!
        assertEquals(3, next.chapterIndex)
        assertEquals(20_000L, next.trackLocalMs)
    }

    @Test
    fun r868_plainZipSkipsZeroByteTracksAndRejectsAllEmpty() {
        val wav = makePcmWav(2)
        val zip = makeZip(listOf("01.wav" to wav, "02.wav" to ByteArray(0), "03.wav" to wav))
        val out = tmp.newFile("r868.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "gap.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        assertEquals(listOf(false, true, false), manifest.tracks.map { it.missing })
        assertTrue(manifest.metadataWarnings.any { it.contains("02.wav") })
        val resolvedGap = AudiobookTimeline.resolveChapterTarget(manifest, 1)!!
        assertEquals(2, resolvedGap.trackIndex)
        assertTrue(resolvedGap.skippedMissingTrack)

        val allEmpty = makeZip(listOf("01.wav" to ByteArray(0)))
        var threw = false
        try {
            LocalAudiobookImporter.packageZipAudiobookToEpub(allEmpty, "sha256", "empty.zip", tmp.newFile("r868_empty.epub"))
        } catch (_: AudiobookImportException) {
            threw = true
        }
        assertTrue("Expected all-empty ZIP to fail", threw)
    }

    @Test
    fun r869_utf8BomAcceptedInLocalW3cManifests() {
        val wav = makePcmWav(2)
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val body = """{"name":"Audio","readingOrder":["01.wav"]}""".toByteArray(Charsets.UTF_8)
        for (name in listOf("manifest.json", "publication.json")) {
            val zip = makeZip(listOf(name to (bom + body), "01.wav" to wav))
            val out = tmp.newFile("r869_$name.epub")
            LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "$name.zip", out)
            val manifest = LocalAudiobookImporter.readManifest(out)!!
            assertEquals("Audio", manifest.title)
            assertEquals(1, manifest.tracks.size)
            assertFalse(manifest.tracks[0].missing)
        }
    }

    @Test
    fun r873_streamedWavUnknownDataSizeUsesBoundedEntryLength() {
        val streamedWav = makePcmWav(6, sampleRate = 24000, unknownDataLen = true, oddMetaChunk = true)
        val normalWav = makePcmWav(6, sampleRate = 24000, unknownDataLen = false)
        val zip = makeZip(listOf("01.wav" to streamedWav, "02.wav" to normalWav))
        val out = tmp.newFile("r873.epub")
        LocalAudiobookImporter.packageZipAudiobookToEpub(zip, "sha256", "streamed.zip", out)
        val manifest = LocalAudiobookImporter.readManifest(out)!!
        assertEquals(6_000L, manifest.tracks[0].durationMs)
        assertEquals(6_000L, manifest.tracks[1].durationMs)
        assertEquals(12_000L, manifest.totalDurationMs)
        val mid = AudiobookTimeline.resolveTarget(manifest, 6_000L)!!
        assertEquals(1, mid.trackIndex)
        assertEquals(0L, mid.trackLocalMs)

        // Rechecking an already-affected legacy manifest corrects the impossible 24h duration
        val badLegacy = manifest.copy(
            totalDurationMs = 89_484_485L,
            tracks = listOf(manifest.tracks[0].copy(durationMs = 89_478_485L), manifest.tracks[1]),
        )
        val fixed = LocalAudiobookImporter.probeMissingTrackDurations(out, badLegacy)
        assertEquals(6_000L, fixed.tracks[0].durationMs)
        assertEquals(12_000L, fixed.totalDurationMs)
    }
}
