package com.holos.reader.epub

import com.holos.reader.audiobook.AudiobookSourceFormat
import com.holos.reader.audiobook.LocalAudiobookImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Boundary tests verifying withdrawal/removal of CBZ & loose image-folder comic import (#210)
 * while preserving natural audiobook track sorting, explicit W3C manifest order, and eligible
 * folder import selection.
 */
class CbzRemovalBoundaryTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun minimalPngBytes(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01,
        0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00,
    )

    private fun minimalMp3Frame(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x00, 0x00,
    )

    private fun writeImageOnlyZip(target: File): File {
        ZipOutputStream(target.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("page1.png"))
            zos.write(minimalPngBytes())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("page2.jpg"))
            zos.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("page10.png"))
            zos.write(minimalPngBytes())
            zos.closeEntry()
        }
        return target
    }

    @Test
    fun audiobookZipWithoutManifestUsesNaturalTrackOrderAndExplicitManifestPreservesTenBeforeTwo() {
        // 1. Direct NaturalOrderComparator check for tracks 1, 2, 10
        val unsorted = listOf("track10.mp3", "track2.mp3", "track1.mp3")
        assertEquals(
            listOf("track1.mp3", "track2.mp3", "track10.mp3"),
            unsorted.sortedWith(NaturalOrderComparator::compare),
        )

        // 2. Unmanifested audiobook ZIP sorts tracks 1, 2, 10 naturally
        val naturalZip = tempDir.newFile("natural_tracks.audiobook")
        ZipOutputStream(naturalZip.outputStream()).use { zos ->
            for (name in listOf("audio/track10.mp3", "audio/track2.mp3", "audio/track1.mp3")) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(minimalMp3Frame())
                zos.closeEntry()
            }
        }
        val naturalOut = File(tempDir.root, "natural_out.epub")
        val naturalPkg = LocalAudiobookImporter.packageZipAudiobookToEpub(
            sourceZipFile = naturalZip,
            sourceSha256 = LocalAudiobookImporter.computeSha256(naturalZip),
            displayName = "natural_tracks.audiobook",
            outputEpubFile = naturalOut,
        )
        assertEquals(AudiobookSourceFormat.ZIP_AUDIOBOOK, naturalPkg.manifest.sourceFormat)
        assertEquals(
            listOf("track1.mp3", "track2.mp3", "track10.mp3"),
            naturalPkg.manifest.tracks.map { it.fileName },
        )

        // 3. Explicit W3C manifest.json readingOrder preserves 10 before 2
        val explicitZip = tempDir.newFile("explicit_order.audiobook")
        val manifestJson = """
            {
              "name": "Explicit Order Book",
              "readingOrder": [
                {"url": "audio/track10.mp3", "name": "Track Ten First", "encodingFormat": "audio/mpeg", "duration": "PT10S"},
                {"url": "audio/track2.mp3", "name": "Track Two Second", "encodingFormat": "audio/mpeg", "duration": "PT10S"},
                {"url": "audio/track1.mp3", "name": "Track One Third", "encodingFormat": "audio/mpeg", "duration": "PT10S"}
              ]
            }
        """.trimIndent()
        ZipOutputStream(explicitZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            for (name in listOf("audio/track1.mp3", "audio/track2.mp3", "audio/track10.mp3")) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(minimalMp3Frame())
                zos.closeEntry()
            }
        }
        val explicitOut = File(tempDir.root, "explicit_out.epub")
        val explicitPkg = LocalAudiobookImporter.packageZipAudiobookToEpub(
            sourceZipFile = explicitZip,
            sourceSha256 = LocalAudiobookImporter.computeSha256(explicitZip),
            displayName = "explicit_order.audiobook",
            outputEpubFile = explicitOut,
        )
        assertEquals(AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP, explicitPkg.manifest.sourceFormat)
        assertEquals(
            listOf("track10.mp3", "track2.mp3", "track1.mp3"),
            explicitPkg.manifest.tracks.map { it.fileName },
        )
    }

    @Test
    fun rejectsCbzComicMimeImageOnlyZipAndLooseImagesOnlyFolderWithZeroConversions() {
        // Picker MIME list must not advertise comic MIME types
        assertFalse(BookImportRegistry.PICKER_MIME_TYPES.contains("application/vnd.comicbook+zip"))
        assertFalse(BookImportRegistry.PICKER_MIME_TYPES.contains("application/x-cbz"))

        // 1. .cbz extension (valid ZIP payload) rejected with IllegalArgumentException & 0 conversions
        val cbzFile = writeImageOnlyZip(tempDir.newFile("volume01.cbz"))
        val outCbz = File(tempDir.root, "out_cbz.epub")
        try {
            BookImportRegistry.prepareStagedFile(cbzFile, "raw-cbz", "volume01.cbz", outCbz, null)
            fail("Expected IllegalArgumentException for .cbz file")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertFalse("CBZ rejection must produce 0 converted EPUBs", outCbz.exists())

        // 2. Non-ZIP .cbz file also rejected with IllegalArgumentException
        val bogusCbz = tempDir.newFile("corrupt.cbz").apply { writeText("not a zip") }
        try {
            BookImportRegistry.detectFormat(bogusCbz, "corrupt.cbz", null)
            fail("Expected IllegalArgumentException for non-ZIP .cbz")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 3. Comic MIME types rejected even without .cbz extension, with 0 conversions
        val disguisedZip = writeImageOnlyZip(tempDir.newFile("disguised.zip"))
        for (comicMime in listOf("application/vnd.comicbook+zip", "application/x-cbz")) {
            val outMime = File(tempDir.root, "out_${comicMime.hashCode()}.epub")
            try {
                BookImportRegistry.prepareStagedFile(disguisedZip, "raw-mime", "disguised.zip", outMime, comicMime)
                fail("Expected IllegalArgumentException for MIME $comicMime")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertFalse("Comic MIME rejection must produce 0 converted EPUBs", outMime.exists())
        }

        // 4. Picture-only .zip fails cleanly (no CBZ sniffing) with 0 conversions
        val imageOnlyZip = writeImageOnlyZip(tempDir.newFile("photos_only.zip"))
        val outImgZip = File(tempDir.root, "out_img_zip.epub")
        try {
            BookImportRegistry.prepareStagedFile(imageOnlyZip, "raw-img-zip", "photos_only.zip", outImgZip, "application/zip")
            fail("Expected Fb2ImportException for picture-only .zip")
        } catch (_: Fb2ImportException) {
            // expected clean failure with 0 conversions
        }
        assertFalse("Image-only ZIP failure must produce 0 converted EPUBs", outImgZip.exists())

        // 5. Loose-images-only folder has 0 eligible folder-import files (0 conversions)
        val looseImageFolderEntries = listOf(
            "001.jpg" to "image/jpeg",
            "002.png" to "image/png",
            "010.webp" to "image/webp",
            "ComicInfo.xml" to "application/xml",
            "issue.cbz" to "application/vnd.comicbook+zip",
            "issue_alt" to "application/x-cbz",
        )
        val selectedFromImageFolder = looseImageFolderEntries.filter { (name, mime) ->
            BookImportRegistry.isSupportedFolderImportFile(name, mime)
        }
        assertTrue(
            "Loose-images-only folder must select 0 files, got $selectedFromImageFolder",
            selectedFromImageFolder.isEmpty(),
        )
    }

    @Test
    fun mixedFolderSelectsOnlyEligibleEpubFb2ZipAndM4bFiles() {
        val mixedFolderEntries = listOf(
            "novel.epub" to "application/epub+zip",
            "classic.fb2.zip" to "application/zip",
            "narration.m4b" to "audio/mp4",
            "comic.cbz" to "application/vnd.comicbook+zip",
            "manga.cbz" to "application/x-cbz",
            "unnamed_comic" to "application/vnd.comicbook+zip",
            "page1.png" to "image/png",
            "page2.jpg" to "image/jpeg",
            "page10.webp" to "image/webp",
            "ComicInfo.xml" to "application/xml",
            "pictures.zip" to "application/zip",
        )

        val selected = mixedFolderEntries
            .filter { (name, mime) -> BookImportRegistry.isSupportedFolderImportFile(name, mime) }
            .map { it.first }

        assertEquals(
            listOf("novel.epub", "classic.fb2.zip", "narration.m4b"),
            selected,
        )
    }
}
