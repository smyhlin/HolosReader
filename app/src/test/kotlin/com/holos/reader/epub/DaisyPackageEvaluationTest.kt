package com.holos.reader.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Deterministic synthetic fixture evaluation suite for Issue #217:
 * Distinguishes DAISY 2.02 and DAISY 3 across text-only, audio-only, and synchronized
 * packages, plus malformed/DRM/missing-audio unsupported package errors.
 */
class DaisyPackageEvaluationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun evaluatesDaisy202TextOnlyFixture() {
        val file = writeZip(
            tmp.newFile("daisy202_text.zip"),
            mapOf(
                "ncc.html" to """<html><head>
                    <title>DAISY 2.02 Text Sample</title>
                    <meta name="dc:title" content="DAISY 2.02 Text Sample"/>
                    <meta name="dc:identifier" content="d202-text-01"/>
                    <meta name="ncc:multimediaType" content="textOnly"/>
                </head><body>
                    <h1 id="h1"><a href="content.html#ch1">Chapter 1</a></h1>
                    <span class="page-normal" id="p1"><a href="content.html#pg1">1</a></span>
                    <h2 id="h2"><a href="content.html#sec1">Section 1.1</a></h2>
                    <span class="noteref" id="nr1"><a href="content.html#fn1">Footnote 1</a></span>
                </body></html>""".toByteArray(),
                "content.html" to """<html><body>
                    <h1 id="ch1">Chapter 1</h1>
                    <span class="page-normal" id="pg1">1</span>
                    <p>Accessible DAISY 2.02 text body.</p>
                    <h2 id="sec1">Section 1.1</h2>
                    <aside id="fn1">Skippable note text.</aside>
                </body></html>""".toByteArray(),
            ),
        )
        ZipFile(file).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_2_02, r.version)
            assertEquals(DaisyModality.TEXT_ONLY, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals("DAISY 2.02 Text Sample", r.title)
            assertEquals(2, r.headings.size)
            assertEquals(1, r.headings[0].level)
            assertEquals(2, r.headings[1].level)
            assertEquals(1, r.pageMarkers.size)
            assertEquals("1", r.pageMarkers[0].label)
            assertTrue(r.notes.isNotEmpty())
            assertFalse(r.supportedForDirectReading)
        }
    }

    @Test
    fun evaluatesDaisy202AudioOnlyFixture() {
        val wav = EpubMediaOverlayTest.synthPcmWav(2000)
        val file = writeZip(
            tmp.newFile("daisy202_audio.zip"),
            mapOf(
                "ncc.html" to """<html><head>
                    <meta name="dc:title" content="DAISY 2.02 Audio Only"/>
                    <meta name="dc:identifier" content="d202-audio-01"/>
                    <meta name="ncc:multimediaType" content="audioOnly"/>
                </head><body>
                    <h1 id="h1"><a href="ch1.smil#par1">Part One</a></h1>
                    <span class="page-normal" id="p1"><a href="ch1.smil#par2">1</a></span>
                </body></html>""".toByteArray(),
                "ch1.smil" to """<smil><body><seq>
                    <par id="par1"><text src="ncc.html#h1"/><audio src="track1.wav" clip-begin="npt=0.000s" clip-end="npt=0.900s"/></par>
                    <par id="par2" class="pagenum"><text src="ncc.html#p1"/><audio src="track1.wav" clip-begin="npt=0.900s" clip-end="npt=1.800s"/></par>
                </seq></body></smil>""".toByteArray(),
                "track1.wav" to wav,
            ),
        )
        ZipFile(file).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_2_02, r.version)
            assertEquals(DaisyModality.AUDIO_ONLY, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals(1, r.headings.size)
            assertEquals(1, r.pageMarkers.size)
            assertEquals(2, r.syncClips.size)
            assertEquals(900L, r.syncClips[1].clipBeginMs)
            assertEquals(1800L, r.syncClips[1].clipEndMs)
            assertTrue(r.syncClips[1].isSkippable)
        }
    }

    @Test
    fun evaluatesDaisy202SynchronizedTextAudioFixture() {
        val wav = EpubMediaOverlayTest.synthPcmWav(2500)
        val file = writeZip(
            tmp.newFile("daisy202_sync.zip"),
            mapOf(
                "ncc.html" to """<html><head>
                    <meta name="dc:title" content="DAISY 2.02 Synchronized"/>
                    <meta name="dc:identifier" content="d202-sync-01"/>
                    <meta name="ncc:multimediaType" content="audioFullText"/>
                </head><body>
                    <h1 id="h1"><a href="ch1.smil#par1">Chapter One</a></h1>
                    <span class="page-normal" id="p1"><a href="ch1.smil#par2">Page 1</a></span>
                    <span class="noteref" id="fn1"><a href="ch1.smil#par3">Note 1</a></span>
                </body></html>""".toByteArray(),
                "content.html" to """<html><body>
                    <h1 id="t1">Chapter One</h1>
                    <p id="t2">Synchronized sentence one.</p>
                    <aside id="t3">Skippable footnote audio.</aside>
                </body></html>""".toByteArray(),
                "ch1.smil" to """<smil><body><seq>
                    <par id="par1"><text src="content.html#t1"/><audio src="ch1.wav" clip-begin="npt=0.000s" clip-end="npt=0.700s"/></par>
                    <par id="par2"><text src="content.html#t2"/><audio src="ch1.wav" clip-begin="npt=0.700s" clip-end="npt=1.500s"/></par>
                    <par id="par3" system-required="footnote-on"><text src="content.html#t3"/><audio src="ch1.wav" clip-begin="npt=1.500s" clip-end="npt=2.300s"/></par>
                </seq></body></smil>""".toByteArray(),
                "ch1.wav" to wav,
            ),
        )
        ZipFile(file).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_2_02, r.version)
            assertEquals(DaisyModality.SYNCHRONIZED_TEXT_AUDIO, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals(3, r.syncClips.size)
            assertTrue(r.syncClips[2].isSkippable)
            assertEquals("content.html#t2", r.syncClips[1].textHref)
        }
    }

    @Test
    fun evaluatesDaisy3TextOnlyAudioOnlyAndSynchronizedFixtures() {
        val wav = EpubMediaOverlayTest.synthPcmWav(2000)

        // 1. DAISY 3 Text-Only
        val d3Text = writeZip(
            tmp.newFile("daisy3_text.zip"),
            mapOf(
                "package.opf" to """<package><metadata>
                    <dc:title>DAISY 3 Text Only</dc:title>
                    <dc:identifier>d3-text-01</dc:identifier>
                    <meta name="dtb:multimediaType" content="textNCX"/>
                </metadata><manifest>
                    <item id="ncx" href="book.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="dt" href="book.xml" media-type="application/x-dtbook+xml"/>
                </manifest></package>""".toByteArray(),
                "book.ncx" to """<ncx><navMap>
                    <navPoint id="np1" class="h1"><navLabel><text>Intro</text></navLabel><content src="book.xml#h1"/></navPoint>
                </navMap><pageList>
                    <pageTarget id="pt1" type="normal"><navLabel><text>1</text></navLabel><content src="book.xml#pg1"/></pageTarget>
                </pageList></ncx>""".toByteArray(),
                "book.xml" to """<dtbook><book><bodymatter><level1>
                    <h1 id="h1">Intro</h1>
                    <pagenum id="pg1" page="normal">1</pagenum>
                    <p>DAISY 3 DTBook text.</p>
                    <note id="n1"><p>DTBook footnote.</p></note>
                </level1></bodymatter></book></dtbook>""".toByteArray(),
            ),
        )
        ZipFile(d3Text).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_3, r.version)
            assertEquals(DaisyModality.TEXT_ONLY, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals(1, r.headings.size)
            assertEquals(1, r.pageMarkers.size)
            assertTrue(r.notes.isNotEmpty())
        }

        // 2. DAISY 3 Audio-Only
        val d3Audio = writeZip(
            tmp.newFile("daisy3_audio.zip"),
            mapOf(
                "package.opf" to """<package><metadata>
                    <dc:title>DAISY 3 Audio Only</dc:title>
                    <dc:identifier>d3-audio-01</dc:identifier>
                    <meta name="dtb:multimediaType" content="audioNCX"/>
                </metadata><manifest>
                    <item id="ncx" href="book.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="sm1" href="ch1.smil" media-type="application/smil"/>
                    <item id="aud1" href="ch1.wav" media-type="audio/wav"/>
                </manifest></package>""".toByteArray(),
                "book.ncx" to """<ncx><navMap>
                    <navPoint id="np1" class="h1"><navLabel><text>Track 1</text></navLabel><content src="ch1.smil#p1"/></navPoint>
                </navMap></ncx>""".toByteArray(),
                "ch1.smil" to """<smil><body><seq>
                    <par id="p1"><audio src="ch1.wav" clipBegin="0:00:00.000" clipEnd="0:00:01.500"/></par>
                </seq></body></smil>""".toByteArray(),
                "ch1.wav" to wav,
            ),
        )
        ZipFile(d3Audio).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_3, r.version)
            assertEquals(DaisyModality.AUDIO_ONLY, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals(1, r.syncClips.size)
            assertEquals(1500L, r.syncClips[0].clipEndMs)
        }

        // 3. DAISY 3 Synchronized Text+Audio
        val d3Sync = writeZip(
            tmp.newFile("daisy3_sync.zip"),
            mapOf(
                "package.opf" to """<package><metadata>
                    <dc:title>DAISY 3 Synchronized</dc:title>
                    <dc:identifier>d3-sync-01</dc:identifier>
                    <meta name="dtb:multimediaType" content="audioFullText"/>
                </metadata><manifest>
                    <item id="ncx" href="book.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="dt" href="book.xml" media-type="application/x-dtbook+xml"/>
                    <item id="sm1" href="ch1.smil" media-type="application/smil"/>
                    <item id="aud1" href="ch1.wav" media-type="audio/wav"/>
                </manifest></package>""".toByteArray(),
                "book.ncx" to """<ncx><navMap>
                    <navPoint id="np1" class="h1"><navLabel><text>Chapter 1</text></navLabel><content src="ch1.smil#p1"/></navPoint>
                </navMap><pageList>
                    <pageTarget id="pt1" type="normal"><navLabel><text>1</text></navLabel><content src="ch1.smil#p2"/></pageTarget>
                </pageList><navList>
                    <navTarget id="nt1"><navLabel><text>Footnote 1</text></navLabel><content src="ch1.smil#p3"/></navTarget>
                </navList></ncx>""".toByteArray(),
                "book.xml" to """<dtbook><book><bodymatter><level1>
                    <h1 id="h1">Chapter 1</h1>
                    <pagenum id="pg1" page="normal">1</pagenum>
                    <p id="s1">Synchronized DTBook sentence.</p>
                    <note id="fn1"><p>Skippable DTBook note.</p></note>
                </level1></bodymatter></book></dtbook>""".toByteArray(),
                "ch1.smil" to """<smil><body><seq>
                    <par id="p1"><text src="book.xml#h1"/><audio src="ch1.wav" clipBegin="0:00:00.000" clipEnd="0:00:00.600"/></par>
                    <par id="p2"><text src="book.xml#s1"/><audio src="ch1.wav" clipBegin="0:00:00.600" clipEnd="0:00:01.300"/></par>
                    <par id="p3" customTest="footnote"><text src="book.xml#fn1"/><audio src="ch1.wav" clipBegin="0:00:01.300" clipEnd="0:00:01.900"/></par>
                </seq></body></smil>""".toByteArray(),
                "ch1.wav" to wav,
            ),
        )
        ZipFile(d3Sync).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_3, r.version)
            assertEquals(DaisyModality.SYNCHRONIZED_TEXT_AUDIO, r.modality)
            assertTrue(r.isValidDaisyPackage)
            assertEquals(1, r.headings.size)
            assertEquals(1, r.pageMarkers.size)
            assertTrue(r.notes.isNotEmpty())
            assertEquals(3, r.syncClips.size)
            assertTrue(r.syncClips[2].isSkippable)
        }
    }

    @Test
    fun reportsExplicitErrorsForDrmMissingAudioAndUnsupportedPackages() {
        val drmZip = writeZip(
            tmp.newFile("daisy_drm.zip"),
            mapOf("book.pdtb" to "<pdtb/>".toByteArray(), "ncc.html" to "<html/>".toByteArray()),
        )
        ZipFile(drmZip).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertTrue(r.isDrmProtected)
            assertFalse(r.isValidDaisyPackage)
            assertTrue(r.errors.any { it.contains("UNSUPPORTED_DRM") })
        }

        val nonDaisy = writeZip(
            tmp.newFile("random.zip"),
            mapOf("readme.txt" to "hello".toByteArray()),
        )
        ZipFile(nonDaisy).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.UNSUPPORTED, r.version)
            assertFalse(r.isValidDaisyPackage)
            assertTrue(r.errors.any { it.contains("UNSUPPORTED_PACKAGE") })
        }

        val missingAudio = writeZip(
            tmp.newFile("daisy202_missing_audio.zip"),
            mapOf(
                "ncc.html" to """<html><head><meta name="ncc:multimediaType" content="audioOnly"/></head><body><h1><a href="ch1.smil#p1">Part 1</a></h1></body></html>""".toByteArray(),
                "ch1.smil" to """<smil><body><seq><par id="p1"><text src="ncc.html#h1"/><audio src="absent.wav" clip-begin="npt=0s" clip-end="npt=1s"/></par></seq></body></smil>""".toByteArray(),
            ),
        )
        ZipFile(missingAudio).use { zip ->
            val r = DaisyPackageEvaluator.inspectZip(zip)
            assertEquals(DaisyVersion.DAISY_2_02, r.version)
            assertFalse(r.isValidDaisyPackage)
            assertEquals(listOf("absent.wav"), r.missingAudioEntries)
            assertTrue(r.errors.any { it.contains("MISSING_AUDIO") })
        }
    }

    private fun writeZip(dest: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return dest
    }
}
