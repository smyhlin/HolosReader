package com.holos.reader.tts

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
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

class NarrationExporterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeSyntheticReadyChapter(
        dir: File,
        bookId: String,
        chapterIndex: Int,
        recipeHex: String,
        sampleRate: Int,
        durationMs: Long,
        freqHz: Double = 440.0,
        blockCount: Int = 2,
    ): File {
        val totalSamples = (sampleRate * durationMs) / 1000L
        val dataBytes = totalSamples * 2L
        val tmpWav = File(dir, "tmp_${bookId}_ch${chapterIndex}.wav.part")
        tmpWav.outputStream().buffered().use { out ->
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt((36L + dataBytes).toInt())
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
            hdr.putInt(dataBytes.toInt())
            out.write(hdr.array())

            val pcm = ByteArray(totalSamples.toInt() * 2)
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples.toInt()) {
                val v = (sin(2.0 * Math.PI * freqHz * i / sampleRate) * 12000.0).toInt().toShort()
                bb.putShort(i * 2, v)
            }
            out.write(pcm)
        }

        val perBlock = totalSamples / blockCount
        val entries = (0 until blockCount).map { b ->
            val start = b * perBlock
            val len = if (b == blockCount - 1) totalSamples - start else perBlock
            OfflineAudioCache.BlockEntry(blockIndex = b, startSample = start, speechSamples = len)
        }
        val targetWav = File(dir, "${bookId}_ch${chapterIndex}_${recipeHex}.wav")
        OfflineAudioCache.publishAtomically(tmpWav, entries, sampleRate, dataBytes, targetWav)
        return targetWav
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(file.readBytes())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun snapshotHashes(wavFiles: List<File>): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (w in wavFiles) {
            for (f in listOf(w, OfflineAudioCache.indexFileFor(w), OfflineAudioCache.readyFileFor(w))) {
                if (f.exists()) map[f.absolutePath] = sha256(f)
            }
        }
        return map
    }

    /**
     * Minimal valid MP4 container builder for JVM unit tests (supports both moov-after-mdat
     * and moov-before-mdat with stco chunk offsets).
     */
    private class SyntheticMp4Encoder(
        private val moovBeforeMdat: Boolean = false,
        private val onEncodeHook: (List<NarrationExporter.ValidatedChapterInput>) -> Unit = {},
    ) : NarrationExporter.ChapterAudioEncoder {
        override fun encodeToMp4(
            chapters: List<NarrationExporter.ValidatedChapterInput>,
            outputMp4: File,
            bitrateBps: Int,
            cancelled: AtomicBoolean,
            onChapterProgress: (Int, String) -> Unit,
        ): NarrationExporter.EncodedAudioResult {
            onEncodeHook(chapters)
            var totalSamples = 0L
            val targetRate = chapters.maxOf { it.validated.sampleRate }
            val boundaries = ArrayList<NarrationExporter.ExportedChapterBoundary>()
            for ((idx, ch) in chapters.withIndex()) {
                if (cancelled.get()) throw NarrationExporter.ExportCancelledException(idx)
                onChapterProgress(idx, ch.spec.title)
                val startSample = totalSamples
                val scaledSamples = (ch.validated.totalSamples * targetRate) / ch.validated.sampleRate
                totalSamples += scaledSamples
                val startMs = startSample * 1000L / targetRate
                val endMs = totalSamples * 1000L / targetRate
                boundaries.add(
                    NarrationExporter.ExportedChapterBoundary(
                        orderIndex = idx,
                        chapterIndex = ch.spec.chapterIndex,
                        title = ch.spec.title,
                        startMs = startMs,
                        endMs = endMs,
                        durationMs = endMs - startMs,
                        sampleCount = scaledSamples,
                        sampleRate = targetRate,
                    )
                )
                onChapterProgress(idx + 1, ch.spec.title)
            }
            outputMp4.writeBytes(buildMinimalMp4(moovBeforeMdat))
            return NarrationExporter.EncodedAudioResult(targetRate, totalSamples, boundaries)
        }

        private fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArray(8 + payload.size)
            ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(out.size)
            System.arraycopy(type.toByteArray(Charsets.ISO_8859_1), 0, out, 4, 4)
            System.arraycopy(payload, 0, out, 8, payload.size)
            return out
        }

        private fun buildMinimalMp4(moovBeforeMdat: Boolean): ByteArray {
            val ftyp = box("ftyp", "mp42\u0000\u0000\u0000\u0000mp42isom".toByteArray(Charsets.ISO_8859_1))
            val mdatPayload = ByteArray(1024) { (it and 0xFF).toByte() }
            val mdat = box("mdat", mdatPayload)

            fun buildMoov(chunkOffset: Int): ByteArray {
                val stcoPayload = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putInt(0) // version + flags
                    .putInt(1) // entry count
                    .putInt(chunkOffset)
                    .array()
                val stbl = box("stbl", box("stco", stcoPayload))
                val minf = box("minf", stbl)
                val mdia = box("mdia", minf)
                val trak = box("trak", mdia)
                return box("moov", trak)
            }

            val baos = ByteArrayOutputStream()
            baos.write(ftyp)
            if (moovBeforeMdat) {
                val probeMoov = buildMoov(0)
                val mdatDataOffset = ftyp.size + probeMoov.size + 8
                baos.write(buildMoov(mdatDataOffset))
                baos.write(mdat)
            } else {
                val mdatDataOffset = ftyp.size + 8
                baos.write(mdat)
                baos.write(buildMoov(mdatDataOffset))
            }
            return baos.toByteArray()
        }
    }

    private fun testProfile() = NarrationExporter.ExportProfile(
        engineMode = "on_device",
        modelId = "holos_fp32",
        speechSpeed = 1.10f,
        effectiveVoices = linkedMapOf("narrator" to "lada", "dialogue" to "oleksandr"),
        addons = listOf("flashsr"),
        recipeSummary = "abcdef0123456789abcdef01",
    )

    @Test
    fun exportsMultiChapterBookPreservingOrderRepeatedTitlesDurationProfileAndVoices() {
        val cacheDir = tmp.newFolder("cache")
        val stagingDir = tmp.newFolder("staging")
        val outFile = File(tmp.root, "book.m4b")

        val ch0 = writeSyntheticReadyChapter(cacheDir, "book1", 0, "aabbccddeeff001122334455", 24000, 1000L)
        val ch1 = writeSyntheticReadyChapter(cacheDir, "book1", 1, "aabbccddeeff001122334455", 24000, 1500L)
        val ch2 = writeSyntheticReadyChapter(cacheDir, "book1", 2, "aabbccddeeff001122334455", 24000, 2000L)

        val request = NarrationExporter.ExportRequest(
            bookId = "book1",
            bookTitle = "Synthetic Chronicle",
            bookAuthor = "Test Author",
            scope = NarrationExporter.ExportScope.BOOK,
            chapters = listOf(
                NarrationExporter.ExportChapterSpec(0, "Інтерлюдія", ch0, listOf(0, 1)),
                NarrationExporter.ExportChapterSpec(1, "Chapter One", ch1, listOf(0, 1)),
                NarrationExporter.ExportChapterSpec(2, "Інтерлюдія", ch2, listOf(0, 1)), // repeated title
            ),
            profile = testProfile(),
        )

        val result = NarrationExporter.export(
            request = request,
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder(moovBeforeMdat = false),
        )

        assertTrue("Expected Success, got $result", result is NarrationExporter.ExportResult.Success)
        val ok = result as NarrationExporter.ExportResult.Success
        assertEquals(NarrationExporter.ExportScope.BOOK, ok.scope)
        assertEquals(4500L, ok.totalDurationMs)
        assertEquals(3, ok.chapters.size)
        assertEquals(listOf("Інтерлюдія", "Chapter One", "Інтерлюдія"), ok.chapters.map { it.title })
        assertEquals(listOf(0L, 1000L, 2500L), ok.chapters.map { it.startMs })
        assertEquals(listOf(1000L, 2500L, 4500L), ok.chapters.map { it.endMs })

        val meta = Mp4M4bMetadata.readMetadata(outFile)
        assertEquals("M4B ", meta.majorBrand)
        assertEquals("Synthetic Chronicle", meta.title)
        assertEquals("Test Author", meta.artist)
        assertEquals("Synthetic Chronicle", meta.album)
        assertEquals("HolosReader", meta.encoder)
        assertEquals(3, meta.chapters.size)
        assertEquals(listOf("Інтерлюдія", "Chapter One", "Інтерлюдія"), meta.chapters.map { it.title })
        assertEquals(listOf(0L, 10_000_000L, 25_000_000L), meta.chapters.map { it.startTime100ns })
        assertEquals("generated_tts", meta.freeformTags["holos_audio_kind"])
        assertEquals("sequential", meta.freeformTags["holos_timeline_mode"])
        assertEquals("book", meta.freeformTags["holos_export_scope"])
        assertEquals("0,1,2", meta.freeformTags["holos_source_chapters"])
        assertEquals("4500", meta.freeformTags["holos_duration_ms"])
        assertEquals("narrator=lada;dialogue=oleksandr", meta.freeformTags["holos_effective_voices"])
        assertTrue(meta.freeformTags["holos_export_profile"].orEmpty().contains("model=holos_fp32"))
        assertTrue(meta.freeformTags["holos_export_profile"].orEmpty().contains("speed=1.10"))
        assertTrue(meta.freeformTags["holos_export_profile"].orEmpty().contains("addons=flashsr"))
        assertEquals(0, stagingDir.listFiles().orEmpty().size)
    }

    @Test
    fun patchesChunkOffsetsWhenMoovPrecedesMdat() {
        val cacheDir = tmp.newFolder("cache_moov_first")
        val stagingDir = tmp.newFolder("staging_moov_first")
        val outFile = File(tmp.root, "moov_first.m4b")
        val ch0 = writeSyntheticReadyChapter(cacheDir, "book2", 0, "11223344556677889900aabb", 24000, 1000L)

        val res = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book2",
                bookTitle = "Moov First",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(NarrationExporter.ExportChapterSpec(0, "Only Chapter", ch0)),
                profile = testProfile(),
            ),
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder(moovBeforeMdat = true),
        )
        assertTrue(res is NarrationExporter.ExportResult.Success)
        val meta = Mp4M4bMetadata.readMetadata(outFile)
        assertEquals("M4B ", meta.majorBrand)
        assertEquals("chapter", meta.freeformTags["holos_export_scope"])
        assertEquals("Moov First — Only Chapter", meta.title)

        // Verify stco chunk offset now points exactly to mdat payload start
        val raw = outFile.readBytes()
        val mdatPos = findFourCc(raw, "mdat")
        val stcoPos = findFourCc(raw, "stco")
        assertTrue(mdatPos > 0 && stcoPos > 0)
        val chunkOffset = ByteBuffer.wrap(raw, stcoPos + 12, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(mdatPos + 4, chunkOffset) // mdatPos is at 'm' of 'mdat', payload is +4
    }

    @Test
    fun marksChapterExportSeparatelyFromFullBookExport() {
        val chName = NarrationExporter.suggestedFileName("My Great Book", NarrationExporter.ExportScope.CHAPTER, 2, "The Bridge")
        val bookName = NarrationExporter.suggestedFileName("My Great Book", NarrationExporter.ExportScope.BOOK)
        assertEquals("My_Great_Book_ch3_The_Bridge.m4b", chName)
        assertEquals("My_Great_Book_audiobook.m4b", bookName)
    }

    @Test
    fun failsClosedOnMissingOrUnreadyChapterAndPreservesSourceHashes() {
        val cacheDir = tmp.newFolder("cache_missing")
        val stagingDir = tmp.newFolder("staging_missing")
        val outFile = File(tmp.root, "should_not_exist.m4b")

        val ch0 = writeSyntheticReadyChapter(cacheDir, "book3", 0, "aabbccddeeff001122334455", 24000, 1000L)
        val ch1Missing = File(cacheDir, "book3_ch1_aabbccddeeff001122334455.wav") // does not exist
        val ch2 = writeSyntheticReadyChapter(cacheDir, "book3", 2, "aabbccddeeff001122334455", 24000, 1000L)

        val beforeHashes = snapshotHashes(listOf(ch0, ch2))

        val result = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book3",
                bookTitle = "Incomplete Book",
                scope = NarrationExporter.ExportScope.BOOK,
                chapters = listOf(
                    NarrationExporter.ExportChapterSpec(0, "Ch 1", ch0),
                    NarrationExporter.ExportChapterSpec(1, "Ch 2", ch1Missing),
                    NarrationExporter.ExportChapterSpec(2, "Ch 3", ch2),
                ),
                profile = testProfile(),
            ),
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder(),
        )

        assertTrue(result is NarrationExporter.ExportResult.Failed)
        val failed = result as NarrationExporter.ExportResult.Failed
        assertEquals(NarrationExporter.ExportProblem.CHAPTER_NOT_READY, failed.problem)
        assertEquals(1, failed.failedChapterIndex)
        assertFalse(outFile.exists())
        assertEquals(beforeHashes, snapshotHashes(listOf(ch0, ch2)))
        // Verify leases were released after failure
        val writeLease = OfflineStorageManager.acquireWrite(ch0)
        assertNotNull(writeLease)
        writeLease?.close()
    }

    @Test
    fun holdsReadLeaseDuringExportBlockingConcurrentWritersAndReleasesAfter() {
        val cacheDir = tmp.newFolder("cache_lease")
        val stagingDir = tmp.newFolder("staging_lease")
        val outFile = File(tmp.root, "leased.m4b")
        val ch0 = writeSyntheticReadyChapter(cacheDir, "book4", 0, "aabbccddeeff001122334455", 24000, 1000L)

        var writerBlockedDuringEncode = false
        val result = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book4",
                bookTitle = "Leased Book",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(NarrationExporter.ExportChapterSpec(0, "Ch 1", ch0)),
                profile = testProfile(),
            ),
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder {
                val writeAttempt = OfflineStorageManager.acquireWrite(ch0)
                writerBlockedDuringEncode = (writeAttempt == null)
                writeAttempt?.close()
            },
        )

        assertTrue(result is NarrationExporter.ExportResult.Success)
        assertTrue("Writer must be blocked by read lease during export", writerBlockedDuringEncode)
        val afterLease = OfflineStorageManager.acquireWrite(ch0)
        assertNotNull("Read lease must be released after export completes", afterLease)
        afterLease?.close()
    }

    @Test
    fun handlesDestinationCancellationAndCleansUpIncompleteOutput() {
        val cacheDir = tmp.newFolder("cache_cancel")
        val stagingDir = tmp.newFolder("staging_cancel")
        val outFile = File(tmp.root, "cancelled.m4b")
        val ch0 = writeSyntheticReadyChapter(cacheDir, "book5", 0, "aabbccddeeff001122334455", 24000, 1000L)
        val beforeHashes = snapshotHashes(listOf(ch0))

        val cancelFlag = AtomicBoolean(false)
        val destination = object : NarrationExporter.ExportDestination {
            override fun openOutputStream(): OutputStream {
                val raw = outFile.outputStream()
                return object : OutputStream() {
                    override fun write(b: Int) {
                        cancelFlag.set(true)
                        raw.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        raw.write(b, off, minOf(len, 16))
                        cancelFlag.set(true)
                    }

                    override fun close() = raw.close()
                }
            }

            override fun cleanupIncomplete(): Boolean = !outFile.exists() || outFile.delete()
        }

        // Trigger cancellation before write finishes by flipping flag during encoder
        val result = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book5",
                bookTitle = "Cancelled Book",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(NarrationExporter.ExportChapterSpec(0, "Ch 1", ch0)),
                profile = testProfile(),
            ),
            destination = destination,
            stagingDir = stagingDir,
            cancelled = cancelFlag,
            encoder = SyntheticMp4Encoder { cancelFlag.set(true) },
        )

        assertTrue(result is NarrationExporter.ExportResult.Cancelled)
        val c = result as NarrationExporter.ExportResult.Cancelled
        assertTrue(c.incompleteOutputCleanedUp)
        assertFalse(outFile.exists())
        assertEquals(0, stagingDir.listFiles().orEmpty().size)
        assertEquals(beforeHashes, snapshotHashes(listOf(ch0)))
    }

    @Test
    fun handlesInsufficientSpacePrecheckAndRuntimeEnospcAndPreservesCache() {
        val cacheDir = tmp.newFolder("cache_space")
        val stagingDir = tmp.newFolder("staging_space")
        val outFile = File(tmp.root, "enospc.m4b")
        val ch0 = writeSyntheticReadyChapter(cacheDir, "book6", 0, "aabbccddeeff001122334455", 24000, 1000L)
        val beforeHashes = snapshotHashes(listOf(ch0))

        // 1. Staging pre-check failure
        val precheckRes = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book6",
                bookTitle = "Low Space",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(NarrationExporter.ExportChapterSpec(0, "Ch 1", ch0)),
                profile = testProfile(),
            ),
            destination = NarrationExporter.FileExportDestination(outFile),
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder(),
            stagingSpaceProvider = { 1024L },
        )
        assertTrue(precheckRes is NarrationExporter.ExportResult.Failed)
        assertEquals(NarrationExporter.ExportProblem.INSUFFICIENT_STORAGE, (precheckRes as NarrationExporter.ExportResult.Failed).problem)
        assertFalse(outFile.exists())

        // 2. Runtime ENOSPC mid-write to destination
        val enospcDest = object : NarrationExporter.ExportDestination {
            override fun openOutputStream(): OutputStream {
                val fos = outFile.outputStream()
                return object : OutputStream() {
                    override fun write(b: Int) {
                        fos.write(b)
                        throw IOException("write failed: ENOSPC (No space left on device)")
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        fos.write(b, off, minOf(len, 32))
                        throw IOException("write failed: ENOSPC (No space left on device)")
                    }

                    override fun close() = fos.close()
                }
            }

            override fun cleanupIncomplete(): Boolean = !outFile.exists() || outFile.delete()
        }

        val runtimeRes = NarrationExporter.export(
            request = NarrationExporter.ExportRequest(
                bookId = "book6",
                bookTitle = "Low Space",
                scope = NarrationExporter.ExportScope.CHAPTER,
                chapters = listOf(NarrationExporter.ExportChapterSpec(0, "Ch 1", ch0)),
                profile = testProfile(),
            ),
            destination = enospcDest,
            stagingDir = stagingDir,
            encoder = SyntheticMp4Encoder(),
        )
        assertTrue(runtimeRes is NarrationExporter.ExportResult.Failed)
        val failed = runtimeRes as NarrationExporter.ExportResult.Failed
        assertEquals(NarrationExporter.ExportProblem.INSUFFICIENT_STORAGE, failed.problem)
        assertTrue(failed.incompleteOutputCleanedUp)
        assertFalse(outFile.exists())
        assertEquals(0, stagingDir.listFiles().orEmpty().size)
        assertEquals(beforeHashes, snapshotHashes(listOf(ch0)))
    }

    @Test
    fun repeatExportSucceedsDeterministicallyWithoutCorruptingCache() {
        val cacheDir = tmp.newFolder("cache_repeat")
        val stagingDir = tmp.newFolder("staging_repeat")
        val out1 = File(tmp.root, "repeat1.m4b")
        val out2 = File(tmp.root, "repeat2.m4b")

        val ch0 = writeSyntheticReadyChapter(cacheDir, "book7", 0, "aabbccddeeff001122334455", 24000, 1200L)
        val ch1 = writeSyntheticReadyChapter(cacheDir, "book7", 1, "aabbccddeeff001122334455", 24000, 1800L)
        val beforeHashes = snapshotHashes(listOf(ch0, ch1))

        val req = NarrationExporter.ExportRequest(
            bookId = "book7",
            bookTitle = "Repeat Book",
            scope = NarrationExporter.ExportScope.BOOK,
            chapters = listOf(
                NarrationExporter.ExportChapterSpec(0, "Part I", ch0, listOf(0, 1)),
                NarrationExporter.ExportChapterSpec(1, "Part II", ch1, listOf(0, 1)),
            ),
            profile = testProfile(),
        )

        val r1 = NarrationExporter.export(req, NarrationExporter.FileExportDestination(out1), stagingDir, encoder = SyntheticMp4Encoder())
        val r2 = NarrationExporter.export(req, NarrationExporter.FileExportDestination(out2), stagingDir, encoder = SyntheticMp4Encoder())

        assertTrue(r1 is NarrationExporter.ExportResult.Success)
        assertTrue(r2 is NarrationExporter.ExportResult.Success)
        assertEquals(r1, r2)
        assertEquals(beforeHashes, snapshotHashes(listOf(ch0, ch1)))
        assertNotNull(OfflineAudioCache.validate(ch0, listOf(0, 1)))
        assertNotNull(OfflineAudioCache.validate(ch1, listOf(0, 1)))
        // Ensure no lingering write lock
        val w = OfflineStorageManager.acquireWrite(ch0)
        assertNotNull(w)
        w?.close()
    }

    private fun findFourCc(bytes: ByteArray, fourcc: String): Int {
        val needle = fourcc.toByteArray(Charsets.ISO_8859_1)
        outer@ for (i in 0..bytes.size - 4) {
            for (j in 0 until 4) {
                if (bytes[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
