package com.holos.reader.audiobook

import com.holos.reader.epub.BookImportRegistry
import com.holos.reader.tts.Mp4M4bMetadata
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
}
