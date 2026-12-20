package com.holos.reader.audiobook

import com.holos.reader.epub.BookImportRegistry
import com.holos.reader.tts.ActivityModality
import com.holos.reader.tts.Mp4M4bMetadata
import com.holos.reader.tts.ProgressEvent
import com.holos.reader.ui.localAudiobookSpeedLabel
import com.holos.reader.ui.localAudiobookSpeeds
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalAudiobookUnitTests {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun displayedRatesRoundTripToTheSelectedPlaybackSpeed() {
        val labels = localAudiobookSpeeds.map(::localAudiobookSpeedLabel)
        assertEquals(listOf("0.75x", "1.0x", "1.25x", "1.5x", "1.75x", "2.0x"), labels)
        assertEquals(localAudiobookSpeeds, labels.map { it.removeSuffix("x").toFloat() })
    }

    @Test
    fun m4bExportedByReaderPreservesChaptersAndExportedTtsProvenance() {
        val rawMp4 = buildMinimalMp4(tempDir.newFile("raw.mp4"), durationMs = 45_000L)
        val m4b = tempDir.newFile("reader_export.m4b")
        Mp4M4bMetadata.writeMetadata(
            inputMp4 = rawMp4,
            outputM4b = m4b,
            spec = Mp4M4bMetadata.MetadataSpec(
                title = "Chronicle Two-Chapter",
                artist = "Holos QA",
                album = "Chronicle Two-Chapter",
                comment = "Exported by HolosReader",
                chapters = listOf(
                    Mp4M4bMetadata.ChapterMark(0L, "Prologue"),
                    Mp4M4bMetadata.ChapterMark(200_000_000L, "Chapter Two"),
                ),
                freeformTags = mapOf(
                    "holos_audio_kind" to "generated_tts",
                    "holos_export_scope" to "book",
                ),
            ),
        )
        val shaBefore = LocalAudiobookImporter.computeSha256(m4b)
        assertEquals(BookImportRegistry.Format.M4B, BookImportRegistry.detectFormat(m4b, "reader_export.m4b", "audio/mp4"))

        val outEpub = tempDir.newFile("packaged_export.epub")
        val packaged = LocalAudiobookImporter.packageM4bToEpub(m4b, shaBefore, "reader_export.m4b", outEpub)

        assertEquals(shaBefore, LocalAudiobookImporter.computeSha256(m4b))
        assertTrue(LocalAudiobookImporter.isAudiobookPackage(outEpub))
        val manifest = LocalAudiobookImporter.readManifest(outEpub)!!
        assertEquals(AudiobookOriginKind.EXPORTED_GENERATED_TTS, manifest.originAudioKind)
        assertEquals(AudiobookSourceFormat.M4B, manifest.sourceFormat)
        assertEquals(45_000L, manifest.totalDurationMs)
        assertTrue(manifest.hasEmbeddedChapters)
        assertEquals(2, manifest.chapters.size)
        assertEquals("Prologue", manifest.chapters[0].title)
        assertEquals(0L, manifest.chapters[0].globalStartMs)
        assertEquals("Chapter Two", manifest.chapters[1].title)
        assertEquals(20_000L, manifest.chapters[1].globalStartMs)
        assertEquals(AudiobookChapterSource.M4B_CHPL, manifest.chapters[1].source)

        // Verify zero-copy STORED span matches original M4B byte-for-byte
        val span = LocalAudiobookImporter.findStoredZipEntrySpan(outEpub, manifest.tracks[0].zipEntryPath)
        assertNotNull(span)
        assertEquals(m4b.length(), span!!.length)
        val extracted = ByteArray(span.length.toInt())
        RandomAccessFile(outEpub, "r").use { raf ->
            raf.seek(span.offset)
            raf.readFully(extracted)
        }
        assertArrayEquals(m4b.readBytes(), extracted)
    }

    @Test
    fun m4bMissingChaptersImportsCleanlyWithFallbackAndWarning() {
        val rawM4b = buildMinimalMp4(tempDir.newFile("no_chapters.m4b"), durationMs = 120_000L)
        val sha = LocalAudiobookImporter.computeSha256(rawM4b)
        val outEpub = tempDir.newFile("no_chapters.epub")
        val res = LocalAudiobookImporter.packageM4bToEpub(rawM4b, sha, "Solo Track.m4b", outEpub)

        assertEquals(AudiobookOriginKind.AUTHORED_AUDIOBOOK, res.manifest.originAudioKind)
        assertFalse(res.manifest.hasEmbeddedChapters)
        assertTrue(res.manifest.metadataWarnings.contains("missing_chapter_metadata"))
        assertEquals(1, res.manifest.chapters.size)
        assertEquals("Solo Track", res.manifest.chapters[0].title)
        assertEquals(AudiobookChapterSource.SINGLE_FILE_FALLBACK, res.manifest.chapters[0].source)
        assertEquals(120_000L, res.manifest.chapters[0].globalEndMs)
    }

    @Test
    fun mp3WithId3ChapMarkersAndCoverParsesAndPackages() {
        val mp3 = buildSyntheticMp3WithChapters(tempDir.newFile("synth_chapters.mp3"))
        assertEquals(BookImportRegistry.Format.MP3, BookImportRegistry.detectFormat(mp3, "synth_chapters.mp3", "audio/mpeg"))

        val parsed = Mp3Id3Metadata.readMetadata(mp3)
        assertEquals("Synthetic MP3 Book", parsed.title)
        assertEquals("Authored Narrator", parsed.artist)
        assertEquals(2, parsed.chapters.size)
        assertEquals("Part One", parsed.chapters[0].title)
        assertEquals(0L, parsed.chapters[0].startMs)
        assertEquals("Part Two", parsed.chapters[1].title)
        assertEquals(15_000L, parsed.chapters[1].startMs)
        assertNotNull(parsed.coverArtBytes)

        val outEpub = tempDir.newFile("mp3_pkg.epub")
        val packaged = LocalAudiobookImporter.packageMp3ToEpub(
            mp3,
            LocalAudiobookImporter.computeSha256(mp3),
            "synth_chapters.mp3",
            outEpub,
        )
        assertEquals(AudiobookOriginKind.AUTHORED_AUDIOBOOK, packaged.manifest.originAudioKind)
        assertEquals(AudiobookSourceFormat.MP3, packaged.manifest.sourceFormat)
        assertTrue(packaged.manifest.hasEmbeddedChapters)
        assertEquals(AudiobookChapterSource.ID3_CHAP, packaged.manifest.chapters[1].source)
        assertEquals(15_000L, packaged.manifest.chapters[1].globalStartMs)
    }

    @Test
    fun w3cManifestWithMissingTrackGapPreservesPlayableTracksAndSkipsGap() {
        val zipFile = tempDir.newFile("w3c_gap.audiobook")
        val manifestJson = """
            {
              "name": "W3C Gap Chronicle",
              "author": "Jane Author",
              "readingOrder": [
                {"url": "audio/ch01.mp3", "name": "Opening", "encodingFormat": "audio/mpeg", "duration": "PT10S"},
                {"url": "audio/ch02_missing.mp3", "name": "Lost Track", "encodingFormat": "audio/mpeg", "duration": "PT15S"},
                {"url": "audio/ch03.mp3", "name": "Finale", "encodingFormat": "audio/mpeg", "duration": "PT20S"}
              ],
              "toc": [
                {"title": "Opening", "href": "audio/ch01.mp3#t=0"},
                {"title": "Lost Track", "href": "audio/ch02_missing.mp3#t=0"},
                {"title": "Finale Intro", "href": "audio/ch03.mp3#t=5"}
              ]
            }
        """.trimIndent()

        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("audio/ch01.mp3"))
            zos.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x00, 0x00))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("audio/ch03.mp3"))
            zos.write(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x11, 0x22))
            zos.closeEntry()
        }

        assertEquals(BookImportRegistry.Format.AUDIOBOOK_ZIP, BookImportRegistry.detectFormat(zipFile, "w3c_gap.audiobook", "application/audiobook+zip"))
        val outEpub = tempDir.newFile("w3c_gap.epub")
        val res = LocalAudiobookImporter.packageZipAudiobookToEpub(
            zipFile,
            LocalAudiobookImporter.computeSha256(zipFile),
            "w3c_gap.audiobook",
            outEpub,
        )

        val m = res.manifest
        assertEquals(AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP, m.sourceFormat)
        assertEquals(3, m.tracks.size)
        assertFalse(m.tracks[0].missing)
        assertTrue(m.tracks[1].missing)
        assertFalse(m.tracks[2].missing)
        assertTrue(m.metadataWarnings.any { it.contains("missing_manifest_track:audio/ch02_missing.mp3") })
        assertEquals(30_000L, m.chapters[2].globalStartMs) // 10s + 15s + 5s fragment

        // Seeking into the missing track (12s) cleanly skips to track 2 (25s)
        val resolved = AudiobookTimeline.resolveTarget(m, 12_000L)!!
        assertTrue(resolved.skippedMissingTrack)
        assertEquals(2, resolved.trackIndex)
        assertEquals(25_000L, resolved.globalPositionMs)
    }

    @Test
    fun bookmarkLocatorRoundTripsAccurately() {
        val loc = AudiobookBookmarkLocator(trackIndex = 1, chapterIndex = 3, positionMs = 123_456L, chapterTitle = "Interlude \"B\"")
        val json = AudiobookManifestJson.serializeBookmarkLocator(loc)
        val parsed = AudiobookManifestJson.parseBookmarkLocator(json)
        assertEquals(loc, parsed)
    }

    @Test
    fun w3cPercentEncodedUrlsDecodeOnceAndEnforceTraversalSafety() {
        val dummyMp3 = buildSyntheticMp3Frames(durationSec = 3)
        val singleZip = tempDir.newFile("w3c_space_single.audiobook")
        ZipOutputStream(singleZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(
                """{"name":"Space case","readingOrder":[{"url":"part%20one.mp3","duration":"PT3S","encodingFormat":"audio/mpeg"}]}"""
                    .toByteArray(Charsets.UTF_8),
            )
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("part one.mp3"))
            zos.write(dummyMp3)
            zos.closeEntry()
        }
        val singleOut = tempDir.newFile("w3c_space_single.epub")
        val singleRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
            singleZip,
            LocalAudiobookImporter.computeSha256(singleZip),
            "w3c_space_single.audiobook",
            singleOut,
        )
        assertEquals(1, singleRes.manifest.tracks.size)
        assertFalse(singleRes.manifest.tracks[0].missing)
        assertTrue(singleRes.manifest.metadataWarnings.isEmpty())
        assertEquals(0, AudiobookTimeline.resolveTarget(singleRes.manifest, 0L)!!.trackIndex)

        val wav1s = buildMinimalWav(durationMs = 1_000L)
        val mixedZip = tempDir.newFile("w3c_encoded_mixed.audiobook")
        val mixedManifest = """
            {
              "name": "Encoded Chronicle",
              "resources": [
                {"url": "covers/cover%20art.jpg", "rel": "cover", "encodingFormat": "image/jpeg"}
              ],
              "readingOrder": [
                {"url": "audio/intro%20one.wav", "duration": "PT1S", "encodingFormat": "audio/wav"},
                {"url": "audio/%D0%A0%D0%BE%D0%B7%D0%B4%D1%96%D0%BB%202.wav", "duration": "PT1S", "encodingFormat": "audio/wav"},
                {"url": "audio/part+three.wav", "duration": "PT1S", "encodingFormat": "audio/wav"},
                {"url": "audio/literal%2520four.wav", "duration": "PT1S", "encodingFormat": "audio/wav"},
                {"url": "audio/missing%20five.wav", "duration": "PT1S", "encodingFormat": "audio/wav"}
              ],
              "toc": [
                {"title": "Intro Marker", "href": "audio/intro%20one.wav#t=1"},
                {"title": "Ukrainian Chapter", "href": "audio/%D0%A0%D0%BE%D0%B7%D0%B4%D1%96%D0%BB%202.wav#t=0"},
                {"title": "Literal Plus", "href": "audio/part+three.wav"},
                {"title": "Literal Percent", "href": "audio/literal%2520four.wav"}
              ]
            }
        """.trimIndent()
        ZipOutputStream(mixedZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(mixedManifest.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("covers/cover art.jpg"))
            zos.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            zos.closeEntry()
            for (name in listOf(
                "audio/intro one.wav",
                "audio/Розділ 2.wav",
                "audio/part+three.wav",
                "audio/literal%20four.wav",
            )) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(wav1s)
                zos.closeEntry()
            }
        }
        val mixedOut = tempDir.newFile("w3c_encoded_mixed.epub")
        val mixedRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
            mixedZip,
            LocalAudiobookImporter.computeSha256(mixedZip),
            "w3c_encoded_mixed.audiobook",
            mixedOut,
        )
        val m = LocalAudiobookImporter.readManifest(mixedOut)!!
        assertEquals(5, m.tracks.size)
        assertFalse(m.tracks[0].missing)
        assertFalse(m.tracks[1].missing)
        assertFalse(m.tracks[2].missing)
        assertFalse(m.tracks[3].missing)
        assertTrue(m.tracks[4].missing)
        assertEquals(listOf("missing_manifest_track:audio/missing%20five.wav"), m.metadataWarnings)
        assertEquals(0, AudiobookTimeline.resolveTarget(m, 0L)!!.trackIndex)
        assertEquals(4, m.chapters.size)
        assertEquals(0, m.chapters[0].trackIndex)
        assertEquals(1_000L, m.chapters[0].startMs)
        assertEquals(1, m.chapters[1].trackIndex)
        assertEquals(2, m.chapters[2].trackIndex)
        assertEquals(3, m.chapters[3].trackIndex)

        // Path traversal and encoded-slash smuggling must be rejected
        assertEquals("", LocalAudiobookImporter.resolveRelativeZipPath("", "../secret.mp3"))
        assertEquals("", LocalAudiobookImporter.resolveRelativeZipPath("", "%2e%2e/secret.mp3"))
        assertEquals("", LocalAudiobookImporter.resolveRelativeZipPath("audio", "../../secret.mp3"))
        assertEquals("", LocalAudiobookImporter.resolveRelativeZipPath("audio", "sub%2f..%2f..%2fsecret.mp3"))
        assertEquals("audio/part one.mp3", LocalAudiobookImporter.resolveRelativeZipPath("audio/sub", "../part%20one.mp3#t=10"))
    }

    @Test
    fun zipAndW3cAudiobooksPreserve1000TracksAndReject1001TracksWithoutPartialOutput() {
        val tinyMp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x00, 0x00)
        fun createArchive(file: File, trackCount: Int, includeW3cManifest: Boolean) {
            ZipOutputStream(file.outputStream()).use { zos ->
                if (includeW3cManifest) {
                    val items = (1..trackCount).joinToString(",") { idx ->
                        val name = String.format(java.util.Locale.US, "%04d.mp3", idx)
                        """{"url":"$name","encodingFormat":"audio/mpeg","duration":"PT3S"}"""
                    }
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"name":"Bulk $trackCount","readingOrder":[$items]}""".toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                for (idx in 1..trackCount) {
                    val name = String.format(java.util.Locale.US, "%04d.mp3", idx)
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(tinyMp3)
                    zos.closeEntry()
                }
            }
        }

        // W3C 1,000 tracks -> succeeds with all 1,000 tracks preserved
        val w3c1000 = tempDir.newFile("w3c_1000.audiobook")
        createArchive(w3c1000, 1_000, includeW3cManifest = true)
        val w3c1000Out = File(tempDir.root, "w3c_1000.epub")
        val w3cRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
            w3c1000,
            LocalAudiobookImporter.computeSha256(w3c1000),
            w3c1000.name,
            w3c1000Out,
        )
        assertEquals(1_000, w3cRes.manifest.tracks.size)
        assertEquals("1000.mp3", w3cRes.manifest.tracks.last().fileName)

        // W3C 1,001 tracks -> fails cleanly with limit + actual count, no output file created
        val w3c1001 = tempDir.newFile("w3c_1001.audiobook")
        createArchive(w3c1001, 1_001, includeW3cManifest = true)
        val w3c1001Out = File(tempDir.root, "w3c_1001.epub")
        val w3cError = try {
            LocalAudiobookImporter.packageZipAudiobookToEpub(
                w3c1001,
                LocalAudiobookImporter.computeSha256(w3c1001),
                w3c1001.name,
                w3c1001Out,
            )
            null
        } catch (e: AudiobookImportException) {
            e
        }
        assertNotNull("W3C archive with 1001 tracks must be rejected", w3cError)
        assertTrue(w3cError!!.message!!.contains("1001"))
        assertTrue(w3cError.message!!.contains("1000"))
        assertFalse("Rejected import must not publish partial EPUB", w3c1001Out.exists())

        // Plain ZIP 1,000 tracks -> succeeds with all 1,000 tracks preserved
        val plain1000 = tempDir.newFile("plain_1000.zip")
        createArchive(plain1000, 1_000, includeW3cManifest = false)
        val plain1000Out = File(tempDir.root, "plain_1000.epub")
        val plainRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
            plain1000,
            LocalAudiobookImporter.computeSha256(plain1000),
            plain1000.name,
            plain1000Out,
        )
        assertEquals(1_000, plainRes.manifest.tracks.size)
        assertEquals("1000.mp3", plainRes.manifest.tracks.last().fileName)

        // Plain ZIP 1,001 tracks -> fails cleanly with limit + actual count, no output file created
        val plain1001 = tempDir.newFile("plain_1001.zip")
        createArchive(plain1001, 1_001, includeW3cManifest = false)
        val plain1001Out = File(tempDir.root, "plain_1001.epub")
        val plainError = try {
            LocalAudiobookImporter.packageZipAudiobookToEpub(
                plain1001,
                LocalAudiobookImporter.computeSha256(plain1001),
                plain1001.name,
                plain1001Out,
            )
            null
        } catch (e: AudiobookImportException) {
            e
        }
        assertNotNull("Plain ZIP archive with 1001 tracks must be rejected", plainError)
        assertTrue(plainError!!.message!!.contains("1001"))
        assertTrue(plainError.message!!.contains("1000"))
        assertFalse("Rejected import must not publish partial EPUB", plain1001Out.exists())
    }

    private fun buildMinimalWav(durationMs: Long, sampleRate: Int = 8_000): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val dataBytes = ((byteRate.toLong() * durationMs) / 1000L).toInt().coerceAtLeast(2)
        val out = ByteArray(44 + dataBytes)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
        bb.putInt(4, 36 + dataBytes)
        out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
        out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
        bb.putInt(16, 16)
        bb.putShort(20, 1) // PCM
        bb.putShort(22, channels.toShort())
        bb.putInt(24, sampleRate)
        bb.putInt(28, byteRate)
        bb.putShort(32, (channels * (bitsPerSample / 8)).toShort())
        bb.putShort(34, bitsPerSample.toShort())
        out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
        bb.putInt(40, dataBytes)
        return out
    }

    @Test
    fun unknownTrackDurationsProbeAtImportAndResolveUnambiguouslyAcrossLegacyImports() {
        val dir = java.nio.file.Files.createTempDirectory("holos-r568-durations").toFile()
        try {
            val mp3_2s = buildSyntheticMp3Frames(2)
            val mp3_3s = buildSyntheticMp3Frames(3)
            val mp3_4s = buildSyntheticMp3Frames(4)

            // 1. Plain 3-track MP3 ZIP (no manifest)
            val plainZip = File(dir, "plain.zip")
            ZipOutputStream(plainZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("01_track.mp3")); zos.write(mp3_2s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("02_track.mp3")); zos.write(mp3_3s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("03_track.mp3")); zos.write(mp3_4s); zos.closeEntry()
            }
            val plainRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
                sourceZipFile = plainZip,
                sourceSha256 = "r568-plain",
                displayName = "Plain Book.zip",
                outputEpubFile = File(dir, "plain.epub"),
            )
            assertTrue("Plain ZIP tracks must probe real durations", plainRes.manifest.tracks.all { it.durationMs > 0L })
            assertEquals(0, AudiobookTimeline.resolveTarget(plainRes.manifest, 0L)!!.trackIndex)
            for (i in 0..2) {
                assertEquals(i, AudiobookTimeline.resolveChapterTarget(plainRes.manifest, i)!!.trackIndex)
            }

            // 2. W3C string URLs (no durations in manifest)
            val w3cStrZip = File(dir, "w3c_strings.zip")
            val w3cStrManifest = """
                {
                  "name": "W3C String URLs",
                  "readingOrder": ["audio/t1.mp3", "audio/t2.mp3", "audio/t3.mp3"]
                }
            """.trimIndent()
            ZipOutputStream(w3cStrZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json")); zos.write(w3cStrManifest.toByteArray()); zos.closeEntry()
                zos.putNextEntry(ZipEntry("audio/t1.mp3")); zos.write(mp3_2s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("audio/t2.mp3")); zos.write(mp3_3s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("audio/t3.mp3")); zos.write(mp3_4s); zos.closeEntry()
            }
            val w3cStrRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
                sourceZipFile = w3cStrZip,
                sourceSha256 = "r568-w3c-str",
                displayName = "W3C Strings.zip",
                outputEpubFile = File(dir, "w3c_strings.epub"),
            )
            assertTrue("W3C string URL tracks must probe real durations", w3cStrRes.manifest.tracks.all { it.durationMs > 0L })
            assertEquals(0, AudiobookTimeline.resolveTarget(w3cStrRes.manifest, 0L)!!.trackIndex)
            for (i in 0..2) {
                assertEquals(i, AudiobookTimeline.resolveChapterTarget(w3cStrRes.manifest, i)!!.trackIndex)
            }

            // 3. W3C with first track missing duration, tracks 1-2 having durations
            val w3cPartialZip = File(dir, "w3c_partial.zip")
            val w3cPartialManifest = """
                {
                  "name": "W3C Partial Durations",
                  "readingOrder": [
                    { "url": "t1.mp3", "name": "Ch 1" },
                    { "url": "t2.mp3", "name": "Ch 2", "duration": "PT3S" },
                    { "url": "t3.mp3", "name": "Ch 3", "duration": "PT4S" }
                  ]
                }
            """.trimIndent()
            ZipOutputStream(w3cPartialZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json")); zos.write(w3cPartialManifest.toByteArray()); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t1.mp3")); zos.write(mp3_2s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t2.mp3")); zos.write(mp3_3s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t3.mp3")); zos.write(mp3_4s); zos.closeEntry()
            }
            val w3cPartialRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
                sourceZipFile = w3cPartialZip,
                sourceSha256 = "r568-w3c-partial",
                displayName = "W3C Partial.zip",
                outputEpubFile = File(dir, "w3c_partial.epub"),
            )
            assertTrue("First track missing duration must be probed", w3cPartialRes.manifest.tracks[0].durationMs > 0L)
            assertEquals(3_000L, w3cPartialRes.manifest.tracks[1].durationMs)
            assertEquals(4_000L, w3cPartialRes.manifest.tracks[2].durationMs)
            assertEquals(0, AudiobookTimeline.resolveTarget(w3cPartialRes.manifest, 0L)!!.trackIndex)
            for (i in 0..2) {
                assertEquals(i, AudiobookTimeline.resolveChapterTarget(w3cPartialRes.manifest, i)!!.trackIndex)
            }

            // 4. W3C with all durations supplied
            val w3cFullZip = File(dir, "w3c_full.zip")
            val w3cFullManifest = """
                {
                  "name": "W3C Full Durations",
                  "readingOrder": [
                    { "url": "t1.mp3", "name": "Ch 1", "duration": "PT10S" },
                    { "url": "t2.mp3", "name": "Ch 2", "duration": "PT20S" },
                    { "url": "t3.mp3", "name": "Ch 3", "duration": "PT30S" }
                  ]
                }
            """.trimIndent()
            ZipOutputStream(w3cFullZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json")); zos.write(w3cFullManifest.toByteArray()); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t1.mp3")); zos.write(mp3_2s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t2.mp3")); zos.write(mp3_3s); zos.closeEntry()
                zos.putNextEntry(ZipEntry("t3.mp3")); zos.write(mp3_4s); zos.closeEntry()
            }
            val w3cFullRes = LocalAudiobookImporter.packageZipAudiobookToEpub(
                sourceZipFile = w3cFullZip,
                sourceSha256 = "r568-w3c-full",
                displayName = "W3C Full.zip",
                outputEpubFile = File(dir, "w3c_full.epub"),
            )
            assertEquals(listOf(10_000L, 20_000L, 30_000L), w3cFullRes.manifest.tracks.map { it.durationMs })
            assertEquals(0, AudiobookTimeline.resolveTarget(w3cFullRes.manifest, 0L)!!.trackIndex)
            for (i in 0..2) {
                assertEquals(i, AudiobookTimeline.resolveChapterTarget(w3cFullRes.manifest, i)!!.trackIndex)
            }

            // 5. Legacy zero-duration manifest (already imported before probing existed)
            val legacyManifest = plainRes.manifest.copy(
                totalDurationMs = 0L,
                tracks = plainRes.manifest.tracks.map { it.copy(durationMs = 0L) },
                chapters = plainRes.manifest.chapters.map { it.copy(startMs = 0L, endMs = 0L, globalStartMs = 0L, globalEndMs = 0L) },
            )
            // Target 0ms MUST map to track 0, never last track
            val initialTarget = AudiobookTimeline.resolveTarget(legacyManifest, 0L)!!
            assertEquals(0, initialTarget.trackIndex)
            assertEquals(0, initialTarget.chapterIndex)
            // Chapters 0, 1, 2 MUST resolve to tracks 0, 1, 2 respectively
            for (i in 0..2) {
                val chTarget = AudiobookTimeline.resolveChapterTarget(legacyManifest, i)!!
                assertEquals(i, chTarget.trackIndex)
                assertEquals(i, chTarget.chapterIndex)
            }
            // Bookmark mid-track 2 round-trips trackLocalMs and resolves unambiguously to track 2 @ 1500ms
            val bm = AudiobookBookmarkLocator(trackIndex = 2, chapterIndex = 2, positionMs = 1_500L, chapterTitle = "Ch 3", trackLocalMs = 1_500L)
            val parsedBm = AudiobookManifestJson.parseBookmarkLocator(AudiobookManifestJson.serializeBookmarkLocator(bm))!!
            assertEquals(1_500L, parsedBm.trackLocalMs)
            val bmTarget = AudiobookTimeline.resolveTrackTarget(legacyManifest, parsedBm.trackIndex, parsedBm.trackLocalMs, parsedBm.chapterIndex)!!
            assertEquals(2, bmTarget.trackIndex)
            assertEquals(1_500L, bmTarget.trackLocalMs)
            assertEquals(2, bmTarget.chapterIndex)

            // Legacy missing-track gap policy preserved even with 0 durations
            val legacyWithGap = legacyManifest.copy(
                tracks = legacyManifest.tracks.mapIndexed { idx, t -> if (idx == 1) t.copy(missing = true) else t },
                chapters = legacyManifest.chapters.mapIndexed { idx, c -> if (idx == 1) c.copy(missingTrack = true) else c },
            )
            val gapResolved = AudiobookTimeline.resolveChapterTarget(legacyWithGap, 1)!!
            assertEquals(2, gapResolved.trackIndex)
            assertTrue(gapResolved.skippedMissingTrack)

            // Rebuilding legacy manifest from packaged EPUB restores real durations without source ZIP
            val rebuilt = LocalAudiobookImporter.probeMissingTrackDurations(plainRes.epubFile, legacyManifest)
            assertTrue("Rebuilt legacy tracks must have probed durations > 0", rebuilt.tracks.all { it.durationMs > 0L })
            assertTrue(rebuilt.totalDurationMs > 0L)
            assertEquals(rebuilt.tracks[0].durationMs, rebuilt.chapters[1].globalStartMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    private open class FakePlayerBackend(
        val trackIndex: Int,
        override val durationMs: Long,
    ) : AudiobookPlayerBackend {
        override var isPlaying: Boolean = false
        override var currentPositionMs: Long = 0L
        var startCount: Int = 0
        var pauseCount: Int = 0
        var stopCount: Int = 0
        var released: Boolean = false
        var speedAppliedCount: Int = 0
        var lastSpeed: Float = 1.0f
        var lastSeekMs: Long = 0L
        var startOrder: MutableList<String>? = null
        var completionListener: (() -> Unit)? = null
        var errorListener: ((Int, Int) -> Boolean)? = null

        override fun seekTo(ms: Long) {
            lastSeekMs = ms
            currentPositionMs = ms
        }

        override fun setSpeed(speed: Float) {
            speedAppliedCount++
            lastSpeed = speed
            startOrder?.add("speed:$speed")
        }

        override fun start() {
            startCount++
            isPlaying = true
            startOrder?.add("start:$trackIndex")
        }

        override fun pause() {
            pauseCount++
            isPlaying = false
        }

        override fun stop() {
            stopCount++
            isPlaying = false
        }

        override fun release() {
            released = true
            isPlaying = false
        }

        override fun setOnCompletionListener(listener: () -> Unit) {
            completionListener = listener
        }

        override fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean) {
            errorListener = listener
        }

        fun fireCompletion() {
            completionListener?.invoke()
        }

        fun fireError(what: Int = 1, extra: Int = -1004) {
            errorListener?.invoke(what, extra)
        }
    }

    private class FakeScheduler : AudiobookScheduler {
        val posted = ArrayDeque<Runnable>()
        val delayed = mutableListOf<Runnable>()

        override fun post(action: Runnable) {
            posted.addLast(action)
        }

        override fun postDelayed(action: Runnable, delayMs: Long) {
            delayed.add(action)
        }

        override fun removeCallbacks(action: Runnable) {
            delayed.removeAll { it === action }
        }

        fun drainPosted() {
            while (posted.isNotEmpty()) {
                posted.removeFirst().run()
            }
        }

        fun fireOneTick() {
            val pending = delayed.toList()
            delayed.clear()
            pending.forEach { it.run() }
        }
    }

    private class FakeServiceBridge : AudiobookServiceBridge {
        var boundController: LocalAudiobookPlaybackController? = null
        var bindCount: Int = 0
        val startedSessions = mutableListOf<Long>()
        var refreshCount: Int = 0
        var resumeRequests: Int = 0
        var stopServiceCount: Int = 0
        var autoGrantFocus: Boolean = false
        var autoGrantResume: Boolean = true
        var eventLog: MutableList<String>? = null

        override fun bind(
            controller: LocalAudiobookPlaybackController,
            onSkipNext: () -> Unit,
            onSkipPrev: () -> Unit,
            onSeekFraction: (Float) -> Unit,
        ) {
            val prev = boundController
            if (prev != null && prev !== controller) {
                prev.retireAsSuperseded()
            }
            bindCount++
            boundController = controller
        }

        override fun start(
            title: String,
            subtitle: String,
            bookId: String,
            album: String,
            positionMs: Long,
            durationMs: Long,
            speed: Float,
            sessionGen: Long,
        ) {
            startedSessions.add(sessionGen)
            eventLog?.add("service.start:$sessionGen")
            if (autoGrantFocus) {
                boundController?.onAudioFocusGranted(sessionGen)
            }
        }

        override fun refresh(
            title: String,
            subtitle: String,
            album: String,
            positionMs: Long,
            durationMs: Long,
            speed: Float,
        ) {
            refreshCount++
        }

        override fun requestResume() {
            resumeRequests++
            eventLog?.add("service.requestResume")
            if (autoGrantResume) {
                boundController?.resumeIfPaused()
            }
        }

        override fun releaseIfOwner(controller: LocalAudiobookPlaybackController, stopService: Boolean) {
            if (stopService && boundController === controller) {
                boundController = null
                stopServiceCount++
            }
        }
    }

    private class FakeStatePersistence : AudiobookStatePersistence {
        val states = mutableMapOf<String, AudiobookPlaybackState>()
        val saves = mutableListOf<AudiobookPlaybackState>()

        override fun load(bookId: String): AudiobookPlaybackState? = states[bookId]
        override fun save(state: AudiobookPlaybackState, syncCommit: Boolean) {
            states[state.bookId] = state
            saves.add(state)
        }
    }

    private data class ProgressRecord(
        val bookId: String,
        val chapterIndex: Int,
        val seconds: Int,
        val addSeconds: Long,
        val reachedEnd: Boolean,
        val event: ProgressEvent,
        val modality: ActivityModality,
    )

    private class FakeProgressRecorder : AudiobookProgressRecorder {
        val records = mutableListOf<ProgressRecord>()
        override fun record(
            bookId: String,
            chapterIndex: Int,
            seconds: Int,
            addSeconds: Long,
            reachedEnd: Boolean,
            event: ProgressEvent,
            modality: ActivityModality,
        ) {
            records.add(ProgressRecord(bookId, chapterIndex, seconds, addSeconds, reachedEnd, event, modality))
        }
    }

    private fun buildThreeTrackManifest(trackDurMs: Long = 10_000L): AudiobookManifest {
        val tracks = (0..2).map { i ->
            AudiobookTrack(
                index = i,
                zipEntryPath = "OEBPS/media/track_00$i.mp3",
                fileName = "t$i.mp3",
                mediaType = "audio/mpeg",
                durationMs = trackDurMs,
                missing = false,
                title = "Chapter ${i + 1}",
            )
        }
        val chapters = (0..2).map { i ->
            AudiobookChapter(
                index = i,
                title = "Chapter ${i + 1}",
                trackIndex = i,
                startMs = 0L,
                endMs = trackDurMs,
                globalStartMs = i * trackDurMs,
                globalEndMs = (i + 1) * trackDurMs,
                source = AudiobookChapterSource.W3C_READING_ORDER,
            )
        }
        return AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP,
            title = "Test Book",
            author = "Author",
            totalDurationMs = trackDurMs * 3,
            hasEmbeddedChapters = true,
            tracks = tracks,
            chapters = chapters,
        )
    }

    @Test
    fun staleCompletionAndErrorCallbacksAreIgnoredAfterStopReleasePauseOrSeek() {
        val manifest = buildThreeTrackManifest(10_000L)
        val createdPlayers = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs)
                createdPlayers.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val persistence = FakeStatePersistence()
        val progress = FakeProgressRecorder()
        val errors = mutableListOf<String>()

        fun makeController(): LocalAudiobookPlaybackController = LocalAudiobookPlaybackController(
            bookId = "book-r571",
            bookFile = File("/tmp/dummy.epub"),
            initialManifest = manifest,
            statePersistence = persistence,
            progressRecorder = progress,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        ).apply {
            listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {}
                override fun onWarning(message: String) {}
                override fun onError(message: String) { errors.add(message) }
            }
        }

        // 1. Queued completion before Stop must NOT start track 1 or re-bind service
        val c1 = makeController()
        c1.startOrResume()
        assertEquals(1, createdPlayers.size)
        val p1 = createdPlayers[0]
        p1.fireCompletion() // queues onTrackCompleted on scheduler
        val bindsBeforeStop = service.bindCount
        c1.stop()
        scheduler.drainPosted()
        assertEquals("No new player may be created after Stop", 1, createdPlayers.size)
        assertFalse(c1.isPlaying)
        assertEquals(bindsBeforeStop, service.bindCount)

        // 2. Queued completion before Pause must NOT advance
        c1.startOrResume()
        val p2 = createdPlayers[1]
        p2.fireCompletion()
        c1.pauseIfPlaying(immediate = true)
        scheduler.drainPosted()
        assertEquals("Paused playback must ignore queued completion", 2, createdPlayers.size)
        assertTrue(c1.isPaused)

        // 3. Queued completion + error before same-track Seek must NOT advance or alert
        c1.resumeIfPaused()
        p2.fireCompletion()
        p2.fireError(1, -38)
        c1.seekToGlobalMs(4_000L, autoPlay = true)
        scheduler.drainPosted()
        assertEquals("Same-track seek must stay at destination after stale completion", 0, c1.snapshot().trackIndex)
        assertEquals(4_000L, c1.snapshot().globalPositionMs)
        assertTrue("Stale error after seek must not alert listener", errors.isEmpty())

        // 4. Current completion after seek advances exactly once (duplicate firing ignored)
        p2.fireCompletion()
        p2.fireCompletion() // duplicate
        scheduler.drainPosted()
        assertEquals("Current completion must advance once to track 1", 3, createdPlayers.size)
        assertEquals(1, c1.snapshot().trackIndex)

        // 5. Stale error from old player p2 after advancing to p3 must NOT pause p3 or alert
        val p3 = createdPlayers[2]
        p2.fireError(1, -1004)
        scheduler.drainPosted()
        assertTrue("Active player p3 must keep playing after old player's error", p3.isPlaying)
        assertTrue("Old player error must not alert listener", errors.isEmpty())

        // 6. Current error on active player p3 pauses and alerts listener once
        p3.fireError(1, -1004)
        scheduler.drainPosted()
        assertTrue(c1.isPaused)
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("-1004"))

        // 7. Queued completion before release() must NOT resurrect playback
        c1.resumeIfPaused()
        p3.fireCompletion()
        c1.release(stopService = true)
        scheduler.drainPosted()
        assertEquals(3, createdPlayers.size)
        assertFalse(c1.isPlaying)
        assertEquals(1, service.stopServiceCount)
    }

    @Test
    fun playbackStartAndChapterAutoplayRequireForegroundAndAudioFocusGrant() {
        // Multi-chapter single-track M4B manifest (same-track chapter selection) + multi-track manifest
        val m4bManifest = AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.M4B,
            title = "M4B Book",
            author = "Narrator",
            totalDurationMs = 30_000L,
            hasEmbeddedChapters = true,
            tracks = listOf(
                AudiobookTrack(0, "OEBPS/media/track_000.m4b", "book.m4b", "audio/mp4", 30_000L, false, "Book"),
            ),
            chapters = listOf(
                AudiobookChapter(0, "Ch 1", 0, 0L, 10_000L, 0L, 10_000L, AudiobookChapterSource.M4B_CHPL),
                AudiobookChapter(1, "Ch 2", 0, 10_000L, 20_000L, 10_000L, 20_000L, AudiobookChapterSource.M4B_CHPL),
                AudiobookChapter(2, "Ch 3", 0, 20_000L, 30_000L, 20_000L, 30_000L, AudiobookChapterSource.M4B_CHPL),
            ),
        )
        val created = mutableListOf<FakePlayerBackend>()
        val eventLog = mutableListOf<String>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs).apply { startOrder = eventLog }
                created.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply {
            autoGrantFocus = false
            this.eventLog = eventLog
        }
        val persistence = FakeStatePersistence()
        val progress = FakeProgressRecorder()

        val m4bCtrl = LocalAudiobookPlaybackController(
            bookId = "m4b-r561",
            bookFile = File("/tmp/m4b.epub"),
            initialManifest = m4bManifest,
            statePersistence = persistence,
            progressRecorder = progress,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        )

        // 1. Non-default 1.5x speed + delayed focus: 0 starts & 0 setSpeed until focus granted
        m4bCtrl.setSpeed(1.5f)
        m4bCtrl.seekToGlobalMs(2_500L, autoPlay = false)
        assertEquals("Paused scrub must never request service/focus", 0, service.startedSessions.size)
        assertEquals("Paused scrub must stay silent", 0, created.size)

        m4bCtrl.startOrResume()
        assertEquals(1, created.size)
        val p1 = created[0]
        assertEquals("Player must NOT start before focus grant", 0, p1.startCount)
        assertEquals("Speed must NOT be applied before focus grant (would auto-start MediaPlayer)", 0, p1.speedAppliedCount)
        assertEquals(2_500L, p1.lastSeekMs)
        assertEquals(1, service.startedSessions.size)
        val gen1 = service.startedSessions.last()

        // Valid grant starts once with 1.5x speed
        m4bCtrl.onAudioFocusGranted(gen1)
        assertEquals(1, p1.startCount)
        assertEquals(1, p1.speedAppliedCount)
        assertEquals(1.5f, p1.lastSpeed)

        // 2. Simulate permanent AUDIOFOCUS_LOSS -> pauseIfPlaying
        m4bCtrl.pauseIfPlaying(immediate = true)
        assertFalse(p1.isPlaying)
        assertTrue(m4bCtrl.isPaused)

        // Same-track M4B chapter tap with autoPlay=true MUST re-request foreground + focus before starting
        m4bCtrl.seekToChapter(1, autoPlay = true)
        assertEquals("Same-track chapter tap after permanent loss must NOT start before focus", 1, p1.startCount)
        assertEquals(10_000L, p1.lastSeekMs)
        assertEquals(2, service.startedSessions.size)
        val gen2 = service.startedSessions.last()

        // Denied focus / failed foreground promotion keeps 0 new starts
        m4bCtrl.onAudioFocusDenied(gen2)
        assertEquals(1, p1.startCount)
        assertTrue(m4bCtrl.isPaused)
        // Late grant for denied gen2 must do nothing
        m4bCtrl.onAudioFocusGranted(gen2)
        assertEquals(1, p1.startCount)

        // 3. Cross-track chapter tap after permanent loss at 1.0x rate
        val multiCtrl = LocalAudiobookPlaybackController(
            bookId = "multi-r561",
            bookFile = File("/tmp/multi.epub"),
            initialManifest = buildThreeTrackManifest(10_000L),
            statePersistence = persistence,
            progressRecorder = progress,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        )
        multiCtrl.startOrResume()
        val mp0 = created.last()
        val gen3 = service.startedSessions.last()
        assertEquals(0, mp0.startCount)
        multiCtrl.onAudioFocusGranted(gen3)
        assertEquals(1, mp0.startCount)
        assertEquals(1.0f, mp0.lastSpeed)

        // Permanent loss, then tap Chapter 2 (different track) with autoPlay=true
        multiCtrl.pauseIfPlaying(immediate = true)
        multiCtrl.seekToChapter(1, autoPlay = true)
        val mp1 = created.last()
        assertEquals(1, mp1.trackIndex)
        assertEquals("Cross-track chapter tap after permanent loss must wait for focus grant", 0, mp1.startCount)
        val gen4 = service.startedSessions.last()
        multiCtrl.onAudioFocusGranted(gen4)
        assertEquals(1, mp1.startCount)

        // Late grant after Stop must do nothing
        multiCtrl.stop()
        multiCtrl.startOrResume()
        val mp2 = created.last()
        val gen5 = service.startedSessions.last()
        multiCtrl.stop()
        multiCtrl.onAudioFocusGranted(gen5)
        assertEquals("Late grant after Stop must not start player", 0, mp2.startCount)
    }

    @Test
    fun sleepEndOfChapterStopsAtChapterBoundaryBeforeNextPlayerAndContinuesSameChapterTracks() {
        // 3 tracks of 1000ms each:
        // Chapter 0 spans track 0 + track 1 (0..2000ms)
        // Chapter 1 starts at track 2 (2000..3000ms)
        val tracks = (0..2).map { i ->
            AudiobookTrack(i, "OEBPS/media/track_00$i.mp3", "t$i.mp3", "audio/mpeg", 1_000L, false, "Track $i")
        }
        val chapters = listOf(
            AudiobookChapter(0, "Chapter 1", 0, 0L, 2_000L, 0L, 2_000L, AudiobookChapterSource.W3C_TOC),
            AudiobookChapter(1, "Chapter 2", 2, 0L, 1_000L, 2_000L, 3_000L, AudiobookChapterSource.W3C_TOC),
        )
        val manifest = AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP,
            title = "Sleep Book",
            author = "Author",
            totalDurationMs = 3_000L,
            hasEmbeddedChapters = true,
            tracks = tracks,
            chapters = chapters,
        )
        val created = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs)
                created.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val persistence = FakeStatePersistence()
        val progress = FakeProgressRecorder()
        val warnings = mutableListOf<String>()

        val ctrl = LocalAudiobookPlaybackController(
            bookId = "sleep-r573",
            bookFile = File("/tmp/sleep.epub"),
            initialManifest = manifest,
            statePersistence = persistence,
            progressRecorder = progress,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 10_000L },
            wallClockMs = { 10_000L },
        ).apply {
            listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {}
                override fun onWarning(message: String) { warnings.add(message) }
                override fun onError(message: String) {}
            }
        }

        // Start on track 0 (Chapter 0) and arm End-of-Chapter sleep timer
        ctrl.startOrResume()
        assertEquals(1, created.size)
        ctrl.setSleepEndOfChapter()
        assertTrue(ctrl.snapshot().sleepEndOfChapter)

        // Track 0 completes -> track 1 is STILL inside Chapter 0, so playback MUST continue!
        created[0].fireCompletion()
        scheduler.drainPosted()
        assertEquals("Same-chapter track boundary must continue to track 1", 2, created.size)
        assertEquals(1, created[1].trackIndex)
        assertTrue(created[1].isPlaying)
        assertTrue("Sleep timer must remain armed across same-chapter tracks", ctrl.snapshot().sleepEndOfChapter)
        assertTrue(warnings.isEmpty())

        // Track 1 completes -> track 2 enters Chapter 1 -> MUST stop BEFORE creating/starting track 2 player!
        created[1].fireCompletion()
        scheduler.drainPosted()
        assertEquals("Must NOT create or start next chapter's MediaPlayer", 2, created.size)
        assertTrue("Old player must be released", created[1].released)
        assertTrue(ctrl.isPaused)
        assertFalse("One-shot sleep timer must be cleared after firing", ctrl.snapshot().sleepEndOfChapter)
        assertEquals("Resume point must be exact start of Chapter 2 (2000ms)", 2_000L, ctrl.snapshot().globalPositionMs)
        assertEquals(2, ctrl.snapshot().trackIndex)
        assertEquals(0L, ctrl.snapshot().trackLocalMs)
        assertEquals(1, ctrl.snapshot().chapterIndex)
        assertEquals(2_000L, persistence.states["sleep-r573"]!!.globalPositionMs)
        assertEquals(1, warnings.size)

        // Later resume starts cleanly on track 2 @ 0ms (2000ms global)
        ctrl.resumeIfPaused()
        assertEquals(3, created.size)
        assertEquals(2, created[2].trackIndex)
        assertEquals(0L, created[2].lastSeekMs)
        assertTrue(created[2].isPlaying)
    }

    @Test
    fun listeningTimeTracksOnlyActivePlaybackAndOnlyNaturalEndMarksFinished() {
        // Track 0 playable (10s), Track 1 playable (10s), Track 2 missing -> Track 1 is last playable track
        val tracks = listOf(
            AudiobookTrack(0, "OEBPS/media/track_000.mp3", "t0.mp3", "audio/mpeg", 10_000L, false, "Ch 1"),
            AudiobookTrack(1, "OEBPS/media/track_001.mp3", "t1.mp3", "audio/mpeg", 10_000L, false, "Ch 2"),
            AudiobookTrack(2, "OEBPS/media/track_002.mp3", "t2.mp3", "audio/mpeg", 10_000L, true, "Ch 3"),
        )
        val chapters = listOf(
            AudiobookChapter(0, "Ch 1", 0, 0L, 10_000L, 0L, 10_000L, AudiobookChapterSource.W3C_READING_ORDER),
            AudiobookChapter(1, "Ch 2", 1, 0L, 10_000L, 10_000L, 20_000L, AudiobookChapterSource.W3C_READING_ORDER),
            AudiobookChapter(2, "Ch 3", 2, 0L, 10_000L, 20_000L, 30_000L, AudiobookChapterSource.W3C_READING_ORDER, missingTrack = true),
        )
        val manifest = AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP,
            title = "Stats Book",
            author = "Author",
            totalDurationMs = 30_000L,
            hasEmbeddedChapters = true,
            tracks = tracks,
            chapters = chapters,
        )
        var nowMs = 1_000L
        var trackingEnabled = true
        val created = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs)
                created.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val persistence = FakeStatePersistence()
        val progress = FakeProgressRecorder()

        val ctrl = LocalAudiobookPlaybackController(
            bookId = "stats-r572",
            bookFile = File("/tmp/stats.epub"),
            initialManifest = manifest,
            statePersistence = persistence,
            progressRecorder = progress,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { nowMs },
            wallClockMs = { nowMs },
            trackingEnabledProvider = { trackingEnabled },
        )

        // 1. Scrubbing/seeking to end while paused records NAVIGATION, 0s, reachedEnd=false
        ctrl.seekToChapter(1, autoPlay = false)
        ctrl.seekToGlobalMs(29_900L, autoPlay = false)
        assertTrue(progress.records.isNotEmpty())
        assertTrue(progress.records.all { it.event == ProgressEvent.NAVIGATION })
        assertTrue(progress.records.all { it.addSeconds == 0L })
        assertTrue(progress.records.all { !it.reachedEnd })
        assertTrue(progress.records.all { it.modality == ActivityModality.LISTENING })

        // 2. Active playback for 5s, paused for 60s -> only 5s added, never paused idle time
        progress.records.clear()
        ctrl.seekToChapter(0, autoPlay = false)
        ctrl.startOrResume()
        nowMs += 5_000L
        ctrl.pauseIfPlaying(immediate = true)
        nowMs += 60_000L
        ctrl.stop()
        assertEquals(5L, progress.records.sumOf { it.addSeconds })
        assertTrue(progress.records.none { it.reachedEnd })

        // 3. Respects tracking disabled setting
        progress.records.clear()
        trackingEnabled = false
        ctrl.startOrResume()
        nowMs += 12_000L
        ctrl.pauseIfPlaying(immediate = true)
        assertEquals(0L, progress.records.sumOf { it.addSeconds })

        // 4. Natural completion of last playable track (track 1; track 2 is missing) marks Finished ONCE
        progress.records.clear()
        trackingEnabled = true
        ctrl.seekToChapter(1, autoPlay = true)
        nowMs += 7_000L
        created.last().fireCompletion()
        scheduler.drainPosted()

        val finishEvents = progress.records.filter { it.reachedEnd }
        assertEquals("Natural completion of last playable track must mark Finished exactly once", 1, finishEvents.size)
        assertEquals(ProgressEvent.AUDIO_CHAPTER_COMPLETE, finishEvents[0].event)
        assertEquals(ActivityModality.LISTENING, finishEvents[0].modality)
        assertEquals(7L, finishEvents[0].addSeconds)

        // Subsequent release must not duplicate reachedEnd or add idle time
        nowMs += 30_000L
        ctrl.release(stopService = true)
        assertEquals(1, progress.records.count { it.reachedEnd })
        assertEquals(7L, progress.records.sumOf { it.addSeconds })
    }

    @Test
    fun activityRecreationReattachesSingleAudiblePlayerAndHandoverRetiresOldOwner() {
        LocalAudiobookPlaybackController.clearRetainedForTest()
        try {
            val manifest = buildThreeTrackManifest(10_000L)
            val created = mutableListOf<FakePlayerBackend>()
            val factory = object : AudiobookPlayerFactory {
                override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                    val p = FakePlayerBackend(track.index, track.durationMs)
                    created.add(p)
                    return p
                }
            }
            val scheduler = FakeScheduler()
            val service = FakeServiceBridge().apply { autoGrantFocus = true }
            val persistence = FakeStatePersistence()
            val progress = FakeProgressRecorder()

            fun newCtrl(id: String): LocalAudiobookPlaybackController = LocalAudiobookPlaybackController(
                bookId = id,
                bookFile = File("/tmp/$id.epub"),
                initialManifest = manifest,
                statePersistence = persistence,
                progressRecorder = progress,
                playerFactory = factory,
                scheduler = scheduler,
                serviceBridge = service,
                elapsedRealtimeMs = { 1_000L },
                wallClockMs = { 1_000L },
            )

            // 1. First Activity opens book-A and starts playing
            val (ctrl1, reattached1) = LocalAudiobookPlaybackController.acquireOrCreate("book-A") { newCtrl("book-A") }
            assertFalse(reattached1)
            val ui1Snapshots = mutableListOf<LocalAudiobookPlaybackController.Snapshot>()
            val ui1Listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) { ui1Snapshots.add(snapshot) }
                override fun onWarning(message: String) {}
                override fun onError(message: String) {}
            }
            ctrl1.listener = ui1Listener
            ctrl1.restoreSavedState()
            ctrl1.bindToMediaService()
            ctrl1.startOrResume()
            assertEquals(1, created.size)
            assertTrue(created[0].isPlaying)
            created[0].currentPositionMs = 4_200L

            // 2. Activity recreates (config change): acquires SAME controller, attaches ui2, old ui1 destroys
            val (ctrl2, reattached2) = LocalAudiobookPlaybackController.acquireOrCreate("book-A") { newCtrl("book-A") }
            assertTrue("Recreation for same book must reattach to active owner", reattached2)
            assertTrue(ctrl1 === ctrl2)
            val ui2Snapshots = mutableListOf<LocalAudiobookPlaybackController.Snapshot>()
            val ui2Listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) { ui2Snapshots.add(snapshot) }
                override fun onWarning(message: String) {}
                override fun onError(message: String) {}
            }
            ctrl2.listener = ui2Listener
            // Old Activity's onDestroy calls detachListener(ui1Listener) — must NOT clear ui2Listener!
            ctrl1.detachListener(ui1Listener)
            assertTrue(ctrl2.listener === ui2Listener)
            // Single audible MediaPlayer still playing; no duplicate created
            assertEquals(1, created.count { it.isPlaying })
            assertEquals(1, created.size)
            assertEquals(4_200L, ctrl2.getCurrentGlobalPositionMs())

            // 3. Handover to a different book retires book-A's player BEFORE book-B plays
            val (ctrlB, reattachedB) = LocalAudiobookPlaybackController.acquireOrCreate("book-B") { newCtrl("book-B") }
            assertFalse(reattachedB)
            assertTrue("Old controller's MediaPlayer must be released on handover", created[0].released)
            assertFalse(created[0].isPlaying)
            assertFalse(ctrl1.isPlaying)
            assertEquals("Service must NOT be stopped during controller handover", 0, service.stopServiceCount)
            ctrlB.bindToMediaService()
            ctrlB.startOrResume()
            assertEquals("Only book-B's MediaPlayer may be audible", 1, created.count { it.isPlaying })
            assertTrue(created[1].isPlaying)

            // 4. Finishing Activity releases & clears retention so reopening creates a fresh controller
            ctrlB.release(stopService = true)
            assertEquals(1, service.stopServiceCount)
            assertEquals(0, created.count { it.isPlaying })
            val (ctrlB2, reattachedB2) = LocalAudiobookPlaybackController.acquireOrCreate("book-B") { newCtrl("book-B") }
            assertFalse("Reopening after finish must create fresh controller", reattachedB2)
            assertFalse(ctrlB === ctrlB2)
        } finally {
            LocalAudiobookPlaybackController.clearRetainedForTest()
        }
    }

    @Test
    fun r721_trackTransitionPreparationFailureReleasesServiceAndPreservesRetryTarget() {
        val manifest = buildThreeTrackManifest(10_000L)
        val created = mutableListOf<FakePlayerBackend>()
        var failTrack1 = true
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                if (failTrack1 && track.index == 1) {
                    throw java.io.IOException("corrupt track 1")
                }
                return FakePlayerBackend(track.index, track.durationMs).also { created.add(it) }
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val errors = mutableListOf<String>()
        val persistence = FakeStatePersistence()
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r721-prep",
            bookFile = File("/tmp/fake.audiobook"),
            initialManifest = manifest,
            statePersistence = persistence,
            progressRecorder = FakeProgressRecorder(),
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        ).apply {
            listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {}
                override fun onWarning(message: String) {}
                override fun onError(message: String) { errors.add(message) }
            }
        }

        ctrl.startOrResume()
        scheduler.drainPosted()
        assertEquals(1, created.size)
        assertTrue(created[0].isPlaying)

        // Tick at 9,500ms on track 0, then complete track 0 into corrupt track 1.
        created[0].currentPositionMs = 9_500L
        scheduler.fireOneTick()
        scheduler.drainPosted()
        created[0].fireCompletion()
        scheduler.drainPosted()

        assertFalse("Controller must be stopped after sync prepare failure", ctrl.isPlaying)
        assertFalse(ctrl.isPaused)
        assertTrue("No ticks may remain scheduled after failure", scheduler.delayed.isEmpty())
        assertTrue("Previous track backend must be released", created[0].released)
        assertTrue("Service ownership must be released", service.boundController == null)
        assertEquals(1, service.stopServiceCount)
        assertEquals(1, errors.size)
        assertEquals("Retry target must be track 1, not track 0 tail", 1, ctrl.snapshot().trackIndex)
        assertEquals(1, ctrl.snapshot().chapterIndex)
        assertEquals(10_000L, ctrl.snapshot().globalPositionMs)
        assertEquals(0L, ctrl.snapshot().trackLocalMs)

        // Repair track 1 and retry: must prepare track 1 at 0ms with fresh focus.
        failTrack1 = false
        ctrl.startOrResume()
        scheduler.drainPosted()
        assertEquals(2, created.size)
        assertEquals(1, created[1].trackIndex)
        assertEquals(0L, created[1].lastSeekMs)
        assertTrue(created[1].isPlaying)
        assertEquals(2, service.startedSessions.size)
        assertTrue(service.boundController === ctrl)

        // Also confirm selecting track 2 directly plays track 2 without replaying track 0 tail.
        ctrl.seekToChapter(2, autoPlay = true)
        scheduler.drainPosted()
        assertEquals(3, created.size)
        assertEquals(2, created[2].trackIndex)
        assertEquals(0L, created[2].lastSeekMs)
        assertTrue(created[2].isPlaying)
    }

    @Test
    fun r721_focusGrantedStartFailureReleasesServiceAndAllowsCleanRetry() {
        val manifest = buildThreeTrackManifest(10_000L)
        val created = mutableListOf<FakePlayerBackend>()
        var failFirstStart = true
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val shouldFail = failFirstStart
                return object : FakePlayerBackend(track.index, track.durationMs) {
                    override fun start() {
                        if (shouldFail) throw IllegalStateException("start rejected")
                        super.start()
                    }
                }.also { created.add(it) }
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val errors = mutableListOf<String>()
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r721-start",
            bookFile = File("/tmp/fake.audiobook"),
            initialManifest = manifest,
            statePersistence = FakeStatePersistence(),
            progressRecorder = FakeProgressRecorder(),
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        ).apply {
            listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {}
                override fun onWarning(message: String) {}
                override fun onError(message: String) { errors.add(message) }
            }
        }

        ctrl.startOrResume()
        scheduler.drainPosted()

        assertFalse("Controller must be stopped after focus-granted start failure", ctrl.isPlaying)
        assertFalse(ctrl.isPaused)
        assertTrue("No ticks may remain scheduled after start failure", scheduler.delayed.isEmpty())
        assertTrue("Failed backend must be released", created[0].released)
        assertTrue("Service ownership must be released", service.boundController == null)
        assertEquals(1, service.stopServiceCount)
        assertEquals(1, errors.size)

        // Retry with working backend requests fresh focus and plays cleanly.
        failFirstStart = false
        ctrl.startOrResume()
        scheduler.drainPosted()
        assertEquals(2, created.size)
        assertTrue(created[1].isPlaying)
        assertEquals(2, service.startedSessions.size)
        assertTrue(service.boundController === ctrl)
    }

    @Test
    fun r721_staleStartFailureCannotStopNewerActiveSession() {
        val manifest = buildThreeTrackManifest(10_000L)
        val created = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend =
                FakePlayerBackend(track.index, track.durationMs).also { created.add(it) }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val errors = mutableListOf<String>()
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r721-stale",
            bookFile = File("/tmp/fake.audiobook"),
            initialManifest = manifest,
            statePersistence = FakeStatePersistence(),
            progressRecorder = FakeProgressRecorder(),
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        ).apply {
            listener = object : LocalAudiobookPlaybackController.Listener {
                override fun onStateChanged(snapshot: LocalAudiobookPlaybackController.Snapshot) {}
                override fun onWarning(message: String) {}
                override fun onError(message: String) { errors.add(message) }
            }
        }

        ctrl.startOrResume()
        scheduler.drainPosted()
        val staleGen = service.startedSessions.last()
        val stalePlayer = created[0]

        // Advance cleanly to track 1.
        created[0].fireCompletion()
        scheduler.drainPosted()
        assertEquals(2, created.size)
        assertTrue(created[1].isPlaying)
        val activeRefreshes = service.refreshCount

        // Deliver a stale failure from the earlier attempt: active track 1 must keep playing.
        val handled = ctrl.handleSyncStartFailure(
            expectedSeq = 0L,
            expectedGeneration = staleGen,
            failedPlayer = stalePlayer,
            message = "stale failure",
        )
        assertFalse(handled)
        assertTrue(ctrl.isPlaying)
        assertFalse(ctrl.isPaused)
        assertTrue(created[1].isPlaying)
        assertFalse(created[1].released)
        assertTrue(service.boundController === ctrl)
        assertEquals(0, service.stopServiceCount)
        assertTrue(errors.isEmpty())
        assertEquals(activeRefreshes, service.refreshCount)
    }

    private fun buildSyntheticMp3Frames(durationSec: Int): ByteArray {
        // MPEG1 Layer III 128kbps 44.1kHz -> 16,000 bytes/sec
        val totalBytes = (durationSec * 16_000).coerceAtLeast(417)
        return ByteArray(totalBytes).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0x90.toByte()
            this[3] = 0x00
        }
    }

    private fun buildMinimalMp4(target: File, durationMs: Long): File {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArray(8 + payload.size)
            ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(out.size)
            System.arraycopy(type.toByteArray(Charsets.ISO_8859_1), 0, out, 4, 4)
            System.arraycopy(payload, 0, out, 8, payload.size)
            return out
        }
        val ftyp = box("ftyp", "M4B \u0000\u0000\u0000\u0000M4B isom".toByteArray(Charsets.ISO_8859_1))
        val mvhdPayload = ByteArray(100)
        val bb = ByteBuffer.wrap(mvhdPayload).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(12, 1000) // timescale = 1000
        bb.putInt(16, durationMs.toInt())
        val moov = box("moov", box("mvhd", mvhdPayload))
        val mdat = box("mdat", ByteArray(64))
        target.writeBytes(ftyp + mdat + moov)
        return target
    }

    private fun buildSyntheticMp3WithChapters(target: File): File {
        fun frame(id: String, payload: ByteArray): ByteArray {
            val out = ByteArray(10 + payload.size)
            System.arraycopy(id.toByteArray(Charsets.ISO_8859_1), 0, out, 0, 4)
            ByteBuffer.wrap(out, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size)
            System.arraycopy(payload, 0, out, 10, payload.size)
            return out
        }
        fun textFrame(id: String, text: String): ByteArray =
            frame(id, byteArrayOf(3) + text.toByteArray(Charsets.UTF_8))

        fun chapFrame(elemId: String, startMs: Int, endMs: Int, title: String): ByteArray {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            dos.write(elemId.toByteArray(Charsets.ISO_8859_1))
            dos.writeByte(0)
            dos.writeInt(startMs)
            dos.writeInt(endMs)
            dos.writeInt(-1)
            dos.writeInt(-1)
            dos.write(textFrame("TIT2", title))
            dos.flush()
            return frame("CHAP", baos.toByteArray())
        }

        val apicPayload = byteArrayOf(3) + "image/jpeg".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0, 0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val frames = textFrame("TIT2", "Synthetic MP3 Book") +
            textFrame("TPE1", "Authored Narrator") +
            frame("APIC", apicPayload) +
            chapFrame("ch1", 0, 15_000, "Part One") +
            chapFrame("ch2", 15_000, 32_000, "Part Two")

        val sz = frames.size
        val id3Hdr = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((sz shr 21) and 0x7F).toByte(),
            ((sz shr 14) and 0x7F).toByte(),
            ((sz shr 7) and 0x7F).toByte(),
            (sz and 0x7F).toByte(),
        )
        // Add a valid MPEG1 Layer3 128kbps 44.1kHz frame sync header + dummy audio bytes
        val mpegAudio = ByteArray(1024).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0x90.toByte()
            this[3] = 0x00
        }
        target.writeBytes(id3Hdr + frames + mpegAudio)
        return target
    }

    @Test
    fun serverDiedReleasesDeadPlayerAndRecreatesOnPlayAfterFocusGrant() {
        val manifest = buildThreeTrackManifest(20_000L)
        val created = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs)
                created.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r677",
            bookFile = File("/tmp/book-r677.epub"),
            initialManifest = manifest,
            statePersistence = FakeStatePersistence(),
            progressRecorder = FakeProgressRecorder(),
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        )
        ctrl.startOrResume()
        assertEquals(1, created.size)
        val dead = created[0]
        assertTrue(dead.isPlaying)
        // Advance checkpoint and inject MEDIA_ERROR_SERVER_DIED (100)
        dead.currentPositionMs = 12_000L
        scheduler.fireOneTick()
        scheduler.drainPosted()
        dead.fireError(what = 100, extra = 0)
        scheduler.drainPosted()
        assertTrue("dead player must be released", dead.released)
        assertEquals("must not auto-recreate before Play", 1, created.size)
        assertFalse((!ctrl.isPaused && ctrl.isPlaying))
        assertTrue(ctrl.isPaused)

        // Denied focus on retry must not start playback
        service.autoGrantFocus = false
        assertTrue(ctrl.resumeIfPaused())
        scheduler.drainPosted()
        assertEquals(2, created.size)
        assertFalse("must not start without focus", created[1].isPlaying)

        // Grant focus on retry -> creates replacement and resumes
        service.autoGrantFocus = true
        ctrl.pauseIfPlaying(immediate = true)
        assertTrue(ctrl.resumeIfPaused())
        scheduler.drainPosted()
        val live = created.last()
        assertTrue("replacement must be playing after focus grant", live.isPlaying)
        // Late error from dead player must not stop replacement
        dead.fireError(what = 100, extra = 0)
        scheduler.drainPosted()
        assertTrue("late error from dead player must not stop replacement", live.isPlaying)
        ctrl.stop()
    }

    @Test
    fun directionalTransportSkipsMissingTracksWithoutRewinding_R676() {
        val tracks = listOf(
            AudiobookTrack(0, "t1.mp3", "t1.mp3", "audio/mpeg", 60_000L, missing = false),
            AudiobookTrack(1, "t2.mp3", "t2.mp3", "audio/mpeg", 60_000L, missing = true),
            AudiobookTrack(2, "t3.mp3", "t3.mp3", "audio/mpeg", 60_000L, missing = false),
        )
        val chapters = listOf(
            AudiobookChapter(0, "Ch 1", 0, 0L, 60_000L, 0L, 60_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = false),
            AudiobookChapter(1, "Ch 2", 1, 0L, 60_000L, 60_000L, 120_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = true),
            AudiobookChapter(2, "Ch 3", 2, 0L, 60_000L, 120_000L, 180_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = false),
        )
        val manifest = AudiobookManifest(
            title = "Gaps",
            author = "Author",
            totalDurationMs = 180_000L,
            hasEmbeddedChapters = true,
            tracks = tracks,
            chapters = chapters,
        )
        // Previous from track 3 at 0 reaches track 1
        val prev = AudiobookTimeline.resolveDirectionalChapterTarget(manifest, 2, -1)
        assertNotNull(prev)
        assertEquals(0, prev!!.trackIndex)
        assertEquals(0, prev.chapterIndex)
        assertTrue(prev.skippedMissingTrack)

        // -15s from track 3 +5s reaches track 1 +50s
        val rew = AudiobookTimeline.resolveRelativeSeekTarget(manifest, 2, 5_000L, -15_000L)
        assertNotNull(rew)
        assertEquals(0, rew!!.trackIndex)
        assertEquals(50_000L, rew.trackLocalMs)
        assertTrue(rew.skippedMissingTrack)

        // Missing last track: Next and +30s from track 2 at +50s never rewind
        val missingEndTracks = listOf(
            AudiobookTrack(0, "t1.mp3", "t1.mp3", "audio/mpeg", 60_000L, missing = false),
            AudiobookTrack(1, "t2.mp3", "t2.mp3", "audio/mpeg", 60_000L, missing = false),
            AudiobookTrack(2, "t3.mp3", "t3.mp3", "audio/mpeg", 60_000L, missing = true),
        )
        val missingEndChapters = listOf(
            AudiobookChapter(0, "Ch 1", 0, 0L, 60_000L, 0L, 60_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = false),
            AudiobookChapter(1, "Ch 2", 1, 0L, 60_000L, 60_000L, 120_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = false),
            AudiobookChapter(2, "Ch 3", 2, 0L, 60_000L, 120_000L, 180_000L, AudiobookChapterSource.TRACK_FALLBACK, missingTrack = true),
        )
        val endManifest = manifest.copy(tracks = missingEndTracks, chapters = missingEndChapters)
        assertEquals(null, AudiobookTimeline.resolveDirectionalChapterTarget(endManifest, 1, +1))
        val fwd = AudiobookTimeline.resolveRelativeSeekTarget(endManifest, 1, 50_000L, +30_000L)
        assertNotNull(fwd)
        assertEquals(1, fwd!!.trackIndex)
        assertEquals(60_000L, fwd.trackLocalMs)
    }

    @Test
    fun finishedAudiobookRestartsFromFirstPlayableTrackOnPlay_R720() {
        val manifest = buildThreeTrackManifest(10_000L)
        val created = mutableListOf<FakePlayerBackend>()
        val factory = object : AudiobookPlayerFactory {
            override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
                val p = FakePlayerBackend(track.index, track.durationMs)
                created.add(p)
                return p
            }
        }
        val scheduler = FakeScheduler()
        val service = FakeServiceBridge().apply { autoGrantFocus = true }
        val persistence = FakeStatePersistence()
        val recorder = FakeProgressRecorder()
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r720",
            bookFile = File("/tmp/book-r720.epub"),
            initialManifest = manifest,
            statePersistence = persistence,
            progressRecorder = recorder,
            playerFactory = factory,
            scheduler = scheduler,
            serviceBridge = service,
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        )
        ctrl.startOrResume()
        // Complete all 3 tracks
        created.last().fireCompletion(); scheduler.drainPosted()
        created.last().fireCompletion(); scheduler.drainPosted()
        created.last().fireCompletion(); scheduler.drainPosted()
        assertTrue("finished state must be persisted as completed", persistence.load("book-r720")!!.completed)
        assertEquals(30_000L, ctrl.snapshot().globalPositionMs)

        // Immediate Play restarts at track 0 offset 0
        ctrl.startOrResume()
        scheduler.drainPosted()
        assertEquals(0, ctrl.snapshot().trackIndex)
        assertEquals(0L, ctrl.snapshot().trackLocalMs)
        assertTrue(ctrl.isPlaying && !ctrl.isPaused)
        ctrl.stop()
    }

    @Test
    fun w3cChapterIndexAtPositionHonorsCrossFileOffset_R769() {
        val chapters = listOf(
            AudiobookChapter(0, "One", 0, 0L, 60_000L, 0L, 60_000L, AudiobookChapterSource.W3C_TOC),
            AudiobookChapter(1, "Two", 1, 30_000L, 60_000L, 90_000L, 120_000L, AudiobookChapterSource.W3C_TOC),
        )
        assertEquals(0, AudiobookTimeline.chapterIndexAtPosition(chapters, 1, 0L, 60_000L))
        assertEquals(0, AudiobookTimeline.chapterIndexAtPosition(chapters, 1, 29_999L, 89_999L))
        assertEquals(1, AudiobookTimeline.chapterIndexAtPosition(chapters, 1, 30_000L, 90_000L))
    }

    @Test
    fun applyProbedManifestBumpsManifestRevision_R770() {
        val zeroTracks = (0..2).map { AudiobookTrack(it, "t$it.mp3", "t$it.mp3", "audio/mpeg", 0L) }
        val zeroChapters = (0..2).map { AudiobookChapter(it, "Ch ${it + 1}", it, 0L, 0L, 0L, 0L, AudiobookChapterSource.TRACK_FALLBACK) }
        val manifest = AudiobookManifest(title = "Probe", author = "Auth", totalDurationMs = 0L, hasEmbeddedChapters = false, tracks = zeroTracks, chapters = zeroChapters)
        val ctrl = LocalAudiobookPlaybackController(
            bookId = "book-r770",
            bookFile = File("/tmp/book-r770.epub"),
            initialManifest = manifest,
            statePersistence = FakeStatePersistence(),
            progressRecorder = FakeProgressRecorder(),
            playerFactory = object : AudiobookPlayerFactory {
                override fun createPrepared(bookFile: File, track: AudiobookTrack) = FakePlayerBackend(track.index, track.durationMs)
            },
            scheduler = FakeScheduler(),
            serviceBridge = FakeServiceBridge(),
            elapsedRealtimeMs = { 1_000L },
            wallClockMs = { 1_000L },
        )
        val rev0 = ctrl.snapshot().manifestRevision
        val probedTracks = (0..2).map { AudiobookTrack(it, "t$it.mp3", "t$it.mp3", "audio/mpeg", 60_000L) }
        ctrl.applyProbedManifest(manifest.copy(tracks = probedTracks, totalDurationMs = 180_000L))
        assertTrue(ctrl.snapshot().manifestRevision > rev0)
        assertEquals(0L, ctrl.manifest.chapters[0].globalStartMs)
        assertEquals(60_000L, ctrl.manifest.chapters[1].globalStartMs)
        assertEquals(120_000L, ctrl.manifest.chapters[2].globalStartMs)
    }
}
