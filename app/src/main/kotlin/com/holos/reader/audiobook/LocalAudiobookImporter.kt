package com.holos.reader.audiobook

import com.holos.reader.epub.NaturalOrderComparator
import com.holos.reader.tts.Mp4M4bMetadata
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class AudiobookImportException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class StoredZipSpan(
    val offset: Long,
    val length: Long,
)

data class PackagedAudiobookResult(
    val epubFile: File,
    val sourceSha256: String,
    val manifest: AudiobookManifest,
)

/**
 * Local authored audiobook importer and zero-copy `STORED` container reader (#214).
 */
object LocalAudiobookImporter {

    const val MAX_TRACKS = 1_000
    const val MAX_SINGLE_AUDIO_BYTES = 512L * 1024L * 1024L
    const val MAX_TOTAL_AUDIO_BYTES = 512L * 1024L * 1024L

    private val SUPPORTED_AUDIO_EXTS = setOf("m4b", "m4a", "mp4", "mp3", "ogg", "opus", "wav", "aac", "flac")
    private val W3C_MANIFEST_NAMES = setOf("manifest.json", "publication.json")

    fun looksLikeMp4Audio(header: ByteArray): Boolean {
        if (header.size < 12) return false
        val boxType = String(header, 4, 4, Charsets.ISO_8859_1)
        if (boxType != "ftyp") return false
        val major = String(header, 8, 4, Charsets.ISO_8859_1)
        return major == "M4B " || major == "M4A " || major == "isom" || major == "mp42" || major == "mp41" || major == "iso2" || major == "qt  "
    }

    fun looksLikeAudiobookZip(file: File): Boolean = try {
        ZipFile(file).use { zip ->
            if (zip.getEntry("META-INF/container.xml") != null) return false
            var hasW3cManifest = false
            var audioCount = 0
            val entries = zip.entries()
            var scanned = 0
            while (entries.hasMoreElements() && scanned < 2_500) {
                scanned++
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val norm = normalizeEntryPath(entry.name)
                val base = norm.substringAfterLast('/').lowercase(Locale.ROOT)
                if (base in W3C_MANIFEST_NAMES) {
                    hasW3cManifest = true
                    break
                }
                if (isSupportedAudioEntryName(norm)) audioCount++
            }
            hasW3cManifest || audioCount > 0
        }
    } catch (_: Exception) {
        false
    }

    fun isAudiobookPackage(bookFile: File): Boolean {
        if (!bookFile.isFile) return false
        return try {
            ZipFile(bookFile).use { zip -> zip.getEntry(AudiobookManifest.MANIFEST_ENTRY_PATH) != null }
        } catch (_: Exception) {
            false
        }
    }

    fun readManifest(bookFile: File): AudiobookManifest? {
        if (!bookFile.isFile) return null
        return try {
            ZipFile(bookFile).use { zip ->
                val entry = zip.getEntry(AudiobookManifest.MANIFEST_ENTRY_PATH) ?: return null
                val json = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                AudiobookManifestJson.parse(json)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun findStoredZipEntrySpan(zipFile: File, entryName: String): StoredZipSpan? {
        if (!zipFile.isFile) return null
        val targetBytes = entryName.toByteArray(Charsets.UTF_8)
        RandomAccessFile(zipFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 22L) return null
            val maxComment = minOf(65_535L, fileLen - 22L)
            val tailSize = (22L + maxComment).toInt()
            val tailOffset = fileLen - tailSize
            val tail = ByteArray(tailSize)
            raf.seek(tailOffset)
            raf.readFully(tail)

            var eocdPos = -1
            for (i in tailSize - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                ) {
                    eocdPos = i
                    break
                }
            }
            if (eocdPos < 0) return null

            val eocdBuf = ByteBuffer.wrap(tail, eocdPos, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val cdEntries = eocdBuf.getShort(10).toInt() and 0xFFFF
            val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL

            var pos = cdOffset
            val cdHdr = ByteArray(46)
            for (idx in 0 until cdEntries) {
                if (pos + 46L > fileLen) break
                raf.seek(pos)
                raf.readFully(cdHdr)
                val bb = ByteBuffer.wrap(cdHdr).order(ByteOrder.LITTLE_ENDIAN)
                if (bb.getInt(0) != 0x02014b50) break
                val method = bb.getShort(10).toInt() and 0xFFFF
                val compSize = bb.getInt(20).toLong() and 0xFFFFFFFFL
                val nameLen = bb.getShort(28).toInt() and 0xFFFF
                val extraLen = bb.getShort(30).toInt() and 0xFFFF
                val commentLen = bb.getShort(32).toInt() and 0xFFFF
                val localHdrOffset = bb.getInt(42).toLong() and 0xFFFFFFFFL

                if (nameLen == targetBytes.size) {
                    val nameBuf = ByteArray(nameLen)
                    raf.readFully(nameBuf)
                    if (nameBuf.contentEquals(targetBytes)) {
                        if (method != ZipEntry.STORED) return null
                        if (localHdrOffset + 30L > fileLen) return null
                        val lfh = ByteArray(30)
                        raf.seek(localHdrOffset)
                        raf.readFully(lfh)
                        val lfhBuf = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
                        if (lfhBuf.getInt(0) != 0x04034b50) return null
                        val localNameLen = lfhBuf.getShort(26).toInt() and 0xFFFF
                        val localExtraLen = lfhBuf.getShort(28).toInt() and 0xFFFF
                        val dataOffset = localHdrOffset + 30L + localNameLen.toLong() + localExtraLen.toLong()
                        if (dataOffset + compSize > fileLen) return null
                        return StoredZipSpan(offset = dataOffset, length = compSize)
                    }
                }
                pos += 46L + nameLen.toLong() + extraLen.toLong() + commentLen.toLong()
            }
        }
        return null
    }

    fun packageM4bToEpub(
        sourceFile: File,
        sourceSha256: String,
        displayName: String?,
        outputEpubFile: File,
        durationFallbackMs: Long = 0L,
    ): PackagedAudiobookResult {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            throw AudiobookImportException("M4B file is empty or unreadable.")
        }
        if (sourceFile.length() > MAX_SINGLE_AUDIO_BYTES) {
            throw AudiobookImportException("Audiobook exceeds maximum import size.")
        }

        val parsed = try {
            Mp4M4bMetadata.readMetadata(sourceFile)
        } catch (e: Exception) {
            throw AudiobookImportException("Invalid M4B/MP4 container: ${e.message}", e)
        }

        val warnings = mutableListOf<String>()
        val fallbackTitle = stripAudioExtension(displayName ?: sourceFile.name).ifBlank { "Untitled Audiobook" }
        val title = parsed.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val author = parsed.artist?.takeIf { it.isNotBlank() } ?: "Unknown Author"
        val originKind = if (parsed.freeformTags["holos_audio_kind"] == "generated_tts") {
            AudiobookOriginKind.EXPORTED_GENERATED_TTS
        } else {
            AudiobookOriginKind.AUTHORED_AUDIOBOOK
        }

        val durationMs = maxOf(parsed.durationMs ?: 0L, durationFallbackMs)
        if (durationMs <= 0L) warnings.add("missing_duration_metadata")

        val trackEntryPath = "OEBPS/media/track_000.m4b"
        val track = AudiobookTrack(
            index = 0,
            zipEntryPath = trackEntryPath,
            fileName = displayName ?: sourceFile.name,
            mediaType = "audio/mp4",
            durationMs = durationMs,
            missing = false,
            title = title,
        )

        val chapters: List<AudiobookChapter>
        val hasEmbeddedChapters: Boolean
        if (parsed.chapters.isNotEmpty()) {
            hasEmbeddedChapters = true
            chapters = parsed.chapters.mapIndexed { idx, mark ->
                val startMs = (mark.startTime100ns / 10_000L).coerceAtLeast(0L)
                val nextStart = parsed.chapters.getOrNull(idx + 1)?.let { (it.startTime100ns / 10_000L).coerceAtLeast(startMs) }
                val endMs = nextStart ?: durationMs.coerceAtLeast(startMs)
                AudiobookChapter(
                    index = idx,
                    title = mark.title.ifBlank { "Chapter ${idx + 1}" },
                    trackIndex = 0,
                    startMs = startMs,
                    endMs = endMs,
                    globalStartMs = startMs,
                    globalEndMs = endMs,
                    source = AudiobookChapterSource.M4B_CHPL,
                )
            }
        } else {
            hasEmbeddedChapters = false
            warnings.add("missing_chapter_metadata")
            chapters = listOf(
                AudiobookChapter(
                    index = 0,
                    title = title,
                    trackIndex = 0,
                    startMs = 0L,
                    endMs = durationMs,
                    globalStartMs = 0L,
                    globalEndMs = durationMs,
                    source = AudiobookChapterSource.SINGLE_FILE_FALLBACK,
                ),
            )
        }

        val manifest = AudiobookManifest(
            originAudioKind = originKind,
            sourceFormat = AudiobookSourceFormat.M4B,
            title = title,
            author = author,
            album = parsed.album.orEmpty(),
            comment = parsed.comment.orEmpty(),
            encoder = parsed.encoder.orEmpty(),
            totalDurationMs = durationMs,
            hasEmbeddedChapters = hasEmbeddedChapters,
            metadataWarnings = warnings,
            freeformTags = parsed.freeformTags,
            tracks = listOf(track),
            chapters = chapters,
        )

        writePackagedEpub(
            outputEpubFile = outputEpubFile,
            manifest = manifest,
            trackSources = listOf(TrackPayload.FromFile(trackEntryPath, sourceFile)),
            coverBytes = parsed.coverArtBytes,
            coverMime = parsed.coverArtMimeType,
        )
        return PackagedAudiobookResult(outputEpubFile, sourceSha256, manifest)
    }

    fun packageMp3ToEpub(
        sourceFile: File,
        sourceSha256: String,
        displayName: String?,
        outputEpubFile: File,
        durationFallbackMs: Long = 0L,
    ): PackagedAudiobookResult {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            throw AudiobookImportException("MP3 file is empty or unreadable.")
        }
        if (sourceFile.length() > MAX_SINGLE_AUDIO_BYTES) {
            throw AudiobookImportException("Audiobook exceeds maximum import size.")
        }

        val parsed = Mp3Id3Metadata.readMetadata(sourceFile)
        val warnings = mutableListOf<String>()
        val fallbackTitle = stripAudioExtension(displayName ?: sourceFile.name).ifBlank { "Untitled Audiobook" }
        val title = parsed.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val author = parsed.artist?.takeIf { it.isNotBlank() } ?: "Unknown Author"

        val maxChapterEnd = parsed.chapters.maxOfOrNull { it.endMs } ?: 0L
        val durationMs = maxOf(parsed.durationMs, durationFallbackMs, maxChapterEnd)
        if (durationMs <= 0L) warnings.add("missing_duration_metadata")

        val trackEntryPath = "OEBPS/media/track_000.mp3"
        val track = AudiobookTrack(
            index = 0,
            zipEntryPath = trackEntryPath,
            fileName = displayName ?: sourceFile.name,
            mediaType = "audio/mpeg",
            durationMs = durationMs,
            missing = false,
            title = title,
        )

        val chapters: List<AudiobookChapter>
        val hasEmbeddedChapters: Boolean
        if (parsed.chapters.isNotEmpty()) {
            hasEmbeddedChapters = true
            chapters = parsed.chapters.mapIndexed { idx, mark ->
                val startMs = mark.startMs.coerceAtLeast(0L)
                val endMs = if (mark.endMs > startMs) mark.endMs else {
                    parsed.chapters.getOrNull(idx + 1)?.startMs?.coerceAtLeast(startMs) ?: durationMs.coerceAtLeast(startMs)
                }
                AudiobookChapter(
                    index = idx,
                    title = mark.title.ifBlank { "Chapter ${idx + 1}" },
                    trackIndex = 0,
                    startMs = startMs,
                    endMs = endMs,
                    globalStartMs = startMs,
                    globalEndMs = endMs,
                    source = AudiobookChapterSource.ID3_CHAP,
                )
            }
        } else {
            hasEmbeddedChapters = false
            warnings.add("missing_chapter_metadata")
            chapters = listOf(
                AudiobookChapter(
                    index = 0,
                    title = title,
                    trackIndex = 0,
                    startMs = 0L,
                    endMs = durationMs,
                    globalStartMs = 0L,
                    globalEndMs = durationMs,
                    source = AudiobookChapterSource.SINGLE_FILE_FALLBACK,
                ),
            )
        }

        val manifest = AudiobookManifest(
            originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
            sourceFormat = AudiobookSourceFormat.MP3,
            title = title,
            author = author,
            album = parsed.album.orEmpty(),
            comment = parsed.comment.orEmpty(),
            totalDurationMs = durationMs,
            hasEmbeddedChapters = hasEmbeddedChapters,
            metadataWarnings = warnings,
            tracks = listOf(track),
            chapters = chapters,
        )

        writePackagedEpub(
            outputEpubFile = outputEpubFile,
            manifest = manifest,
            trackSources = listOf(TrackPayload.FromFile(trackEntryPath, sourceFile)),
            coverBytes = parsed.coverArtBytes,
            coverMime = parsed.coverArtMimeType,
        )
        return PackagedAudiobookResult(outputEpubFile, sourceSha256, manifest)
    }

    fun packageZipAudiobookToEpub(
        sourceZipFile: File,
        sourceSha256: String,
        displayName: String?,
        outputEpubFile: File,
    ): PackagedAudiobookResult {
        if (!sourceZipFile.isFile || sourceZipFile.length() <= 0L) {
            throw AudiobookImportException("Audiobook archive is empty or unreadable.")
        }

        ZipFile(sourceZipFile).use { zip ->
            val allEntries = LinkedHashMap<String, ZipEntry>()
            val enumeration = zip.entries()
            var count = 0
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                count++
                if (count > 5_000) throw AudiobookImportException("Audiobook archive exceeds maximum entry count.")
                if (!entry.isDirectory) {
                    val norm = normalizeEntryPath(entry.name)
                    if (norm.isNotEmpty() && !isUnsafePath(norm)) {
                        if (allEntries.containsKey(norm)) {
                            throw AudiobookImportException("Audiobook archive contains duplicate entry path: $norm")
                        }
                        allEntries[norm] = entry
                    }
                }
            }

            val manifestEntryPath = selectW3cManifestEntryPath(allEntries.keys)

            val warnings = mutableListOf<String>()
            val fallbackTitle = stripAudioExtension(displayName ?: sourceZipFile.name).ifBlank { "Untitled Audiobook" }

            var title = fallbackTitle
            var author = "Unknown Author"
            var coverBytes: ByteArray? = null
            var coverMime: String? = null
            val sourceFormat: AudiobookSourceFormat
            val tracks = mutableListOf<AudiobookTrack>()
            val trackPayloads = mutableListOf<TrackPayload>()
            val chapters = mutableListOf<AudiobookChapter>()
            var hasEmbeddedChapters = false

            if (manifestEntryPath != null) {
                sourceFormat = AudiobookSourceFormat.W3C_AUDIOBOOK_ZIP
                val manifestDir = manifestEntryPath.substringBeforeLast('/', "")
                val manifestEntry = allEntries[manifestEntryPath]!!
                if (manifestEntry.size > 2L * 1024L * 1024L) {
                    throw AudiobookImportException("W3C audiobook manifest exceeds 2 MiB limit.")
                }
                val rawManifestJson = zip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val manifestJson = if (rawManifestJson.startsWith('\uFEFF')) rawManifestJson.substring(1) else rawManifestJson
                val parsedW3c = try {
                    W3cAudiobookManifestParser.parse(manifestJson)
                } catch (e: Exception) {
                    throw AudiobookImportException("Invalid W3C audiobook manifest: ${e.message}", e)
                }

                title = parsedW3c.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
                author = parsedW3c.author?.takeIf { it.isNotBlank() } ?: "Unknown Author"

                parsedW3c.coverHref?.let { href ->
                    val resolved = resolveRelativeZipPath(manifestDir, href)
                    if (resolved.isNotEmpty()) {
                        allEntries[resolved]?.let { ce ->
                            if (ce.size in 1L..(8L * 1024L * 1024L)) {
                                coverBytes = zip.getInputStream(ce).use { it.readBytes() }
                                coverMime = mimeFromImagePath(resolved)
                            }
                        }
                    }
                }

                if (parsedW3c.readingOrder.isEmpty()) {
                    throw AudiobookImportException("W3C audiobook manifest has empty readingOrder.")
                }
                if (parsedW3c.readingOrder.size > MAX_TRACKS) {
                    throw AudiobookImportException(
                        "Audiobook archive contains ${parsedW3c.readingOrder.size} tracks, which exceeds the maximum supported limit of $MAX_TRACKS tracks. Split the archive into smaller parts and try again.",
                    )
                }

                val hrefToTrackIndex = LinkedHashMap<String, Int>()
                var totalAudioBytes = 0L
                var playableCount = 0

                parsedW3c.readingOrder.forEachIndexed { idx, ref ->
                    val resolved = resolveRelativeZipPath(manifestDir, ref.url)
                    val zipEntry = if (resolved.isNotEmpty()) allEntries[resolved] else null
                    val ext = resolved.ifEmpty { ref.url }.substringAfterLast('.', "mp3").lowercase(Locale.ROOT)
                    val targetEntryPath = String.format(Locale.US, "OEBPS/media/track_%03d.%s", idx, ext)
                    val mediaType = ref.encodingFormat?.takeIf { it.isNotBlank() } ?: mimeFromAudioExt(ext)
                    if (resolved.isNotEmpty()) hrefToTrackIndex[resolved] = idx
                    hrefToTrackIndex[ref.url] = idx

                    if (zipEntry == null || zipEntry.size <= 0L) {
                        warnings.add("missing_manifest_track:${ref.url}")
                        tracks.add(
                            AudiobookTrack(
                                index = idx,
                                zipEntryPath = targetEntryPath,
                                fileName = ref.url.substringAfterLast('/'),
                                mediaType = mediaType,
                                durationMs = ref.durationMs ?: 0L,
                                missing = true,
                                title = ref.title ?: stripAudioExtension(ref.url.substringAfterLast('/')),
                            ),
                        )
                    } else {
                        totalAudioBytes += zipEntry.size.coerceAtLeast(0L)
                        if (totalAudioBytes > MAX_TOTAL_AUDIO_BYTES) {
                            throw AudiobookImportException("Audiobook archive exceeds maximum total audio size.")
                        }
                        playableCount++
                        val probedDurationMs = (ref.durationMs ?: 0L).takeIf { it > 0L }
                            ?: probeAudioStreamDurationMs(zip, zipEntry, ext)
                        tracks.add(
                            AudiobookTrack(
                                index = idx,
                                zipEntryPath = targetEntryPath,
                                fileName = ref.url.substringAfterLast('/'),
                                mediaType = mediaType,
                                durationMs = probedDurationMs,
                                missing = false,
                                title = ref.title ?: stripAudioExtension(ref.url.substringAfterLast('/')),
                            ),
                        )
                        trackPayloads.add(TrackPayload.FromZipEntry(targetEntryPath, sourceZipFile, zipEntry.name))
                    }
                }

                if (playableCount == 0) {
                    throw AudiobookImportException("W3C audiobook manifest has no playable audio tracks present in archive.")
                }

                val trackStarts = AudiobookTimeline.trackGlobalStarts(tracks)
                if (parsedW3c.toc.isNotEmpty()) {
                    hasEmbeddedChapters = true
                    parsedW3c.toc.forEach { tocItem ->
                        val resolved = resolveRelativeZipPath(manifestDir, tocItem.href)
                        val tIdx = (if (resolved.isNotEmpty()) hrefToTrackIndex[resolved] else null)
                            ?: hrefToTrackIndex[tocItem.href]
                        if (tIdx == null) {
                            warnings.add("missing_toc_target:${tocItem.href}")
                            return@forEach
                        }
                        val track = tracks[tIdx]
                        val startMs = (tocItem.startMs ?: 0L).coerceAtLeast(0L)
                        val globalStart = trackStarts[tIdx] + startMs
                        val globalEnd = (trackStarts[tIdx] + track.durationMs).coerceAtLeast(globalStart)
                        chapters.add(
                            AudiobookChapter(
                                index = chapters.size,
                                title = tocItem.title,
                                trackIndex = tIdx,
                                startMs = startMs,
                                endMs = track.durationMs.coerceAtLeast(startMs),
                                globalStartMs = globalStart,
                                globalEndMs = globalEnd,
                                source = AudiobookChapterSource.W3C_TOC,
                                missingTrack = track.missing,
                            ),
                        )
                    }
                }

                if (chapters.isEmpty()) {
                    hasEmbeddedChapters = tracks.size > 1
                    tracks.forEachIndexed { idx, t ->
                        val gStart = trackStarts[idx]
                        chapters.add(
                            AudiobookChapter(
                                index = idx,
                                title = t.title.ifBlank { "Track ${idx + 1}" },
                                trackIndex = idx,
                                startMs = 0L,
                                endMs = t.durationMs,
                                globalStartMs = gStart,
                                globalEndMs = gStart + t.durationMs,
                                source = AudiobookChapterSource.W3C_READING_ORDER,
                                missingTrack = t.missing,
                            ),
                        )
                    }
                }
            } else {
                sourceFormat = AudiobookSourceFormat.ZIP_AUDIOBOOK
                val audioNames = allEntries.keys
                    .filter(::isSupportedAudioEntryName)
                    .sortedWith(NaturalOrderComparator::compare)
                if (audioNames.isEmpty()) {
                    throw AudiobookImportException("ZIP archive contains no supported audio tracks.")
                }
                if (audioNames.size > MAX_TRACKS) {
                    throw AudiobookImportException(
                        "Audiobook archive contains ${audioNames.size} tracks, which exceeds the maximum supported limit of $MAX_TRACKS tracks. Split the archive into smaller parts and try again.",
                    )
                }

                detectTrackNumberGaps(audioNames).forEach { warnings.add("multi_file_sequence_gap:$it") }

                var totalAudioBytes = 0L
                var playableCount = 0
                audioNames.forEachIndexed { idx, name ->
                    val entry = allEntries[name]!!
                    val ext = name.substringAfterLast('.', "mp3").lowercase(Locale.ROOT)
                    val targetEntryPath = String.format(Locale.US, "OEBPS/media/track_%03d.%s", idx, ext)
                    val trackTitle = stripAudioExtension(name.substringAfterLast('/')).ifBlank { "Track ${idx + 1}" }
                    if (entry.size <= 0L) {
                        warnings.add("missing_zip_track:$name")
                        tracks.add(
                            AudiobookTrack(
                                index = idx,
                                zipEntryPath = targetEntryPath,
                                fileName = name.substringAfterLast('/'),
                                mediaType = mimeFromAudioExt(ext),
                                durationMs = 0L,
                                missing = true,
                                title = trackTitle,
                            ),
                        )
                    } else {
                        totalAudioBytes += entry.size.coerceAtLeast(0L)
                        if (totalAudioBytes > MAX_TOTAL_AUDIO_BYTES) {
                            throw AudiobookImportException("Audiobook archive exceeds maximum total audio size.")
                        }
                        playableCount++
                        val probedDurationMs = probeAudioStreamDurationMs(zip, entry, ext)
                        tracks.add(
                            AudiobookTrack(
                                index = idx,
                                zipEntryPath = targetEntryPath,
                                fileName = name.substringAfterLast('/'),
                                mediaType = mimeFromAudioExt(ext),
                                durationMs = probedDurationMs,
                                missing = false,
                                title = trackTitle,
                            ),
                        )
                        trackPayloads.add(TrackPayload.FromZipEntry(targetEntryPath, sourceZipFile, entry.name))
                    }
                }

                if (playableCount == 0) {
                    throw AudiobookImportException("ZIP archive contains no playable audio tracks.")
                }

                hasEmbeddedChapters = false
                warnings.add("missing_chapter_metadata")
                val trackStarts = AudiobookTimeline.trackGlobalStarts(tracks)
                tracks.forEachIndexed { idx, t ->
                    val gStart = trackStarts[idx]
                    chapters.add(
                        AudiobookChapter(
                            index = idx,
                            title = t.title,
                            trackIndex = idx,
                            startMs = 0L,
                            endMs = t.durationMs,
                            globalStartMs = gStart,
                            globalEndMs = gStart + t.durationMs,
                            source = AudiobookChapterSource.TRACK_FALLBACK,
                            missingTrack = t.missing,
                        ),
                    )
                }
            }

            val totalDurationMs = tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
            val manifest = AudiobookManifest(
                originAudioKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
                sourceFormat = sourceFormat,
                title = title,
                author = author,
                totalDurationMs = totalDurationMs,
                hasEmbeddedChapters = hasEmbeddedChapters,
                metadataWarnings = warnings,
                tracks = tracks,
                chapters = chapters,
            )

            writePackagedEpub(outputEpubFile, manifest, trackPayloads, coverBytes, coverMime)
            return PackagedAudiobookResult(outputEpubFile, sourceSha256, manifest)
        }
    }

    /**
     * Rebuilds missing track durations for legacy packaged audiobooks already stored in the
     * library without requiring the original source archive.
     */
    fun probeMissingTrackDurations(bookFile: File, manifest: AudiobookManifest): AudiobookManifest {
        val needsCheck = manifest.tracks.any { t ->
            !t.missing && (t.durationMs <= 0L || t.zipEntryPath.endsWith(".wav", ignoreCase = true))
        }
        if (!bookFile.isFile || !needsCheck) {
            return manifest
        }
        return try {
            ZipFile(bookFile).use { zip ->
                var changed = false
                var correctedImpossible = false
                val updatedTracks = manifest.tracks.map { track ->
                    if (track.missing) {
                        track
                    } else {
                        val entry = zip.getEntry(track.zipEntryPath)
                        val ext = track.zipEntryPath.substringAfterLast('.', "mp3").lowercase(Locale.ROOT)
                        if (track.durationMs <= 0L) {
                            val probed = if (entry != null && entry.size > 0L) {
                                probeAudioStreamDurationMs(zip, entry, ext)
                            } else {
                                0L
                            }
                            if (probed > 0L) {
                                changed = true
                                track.copy(durationMs = probed)
                            } else {
                                track
                            }
                        } else if (ext == "wav" && entry != null && entry.size > 0L) {
                            val probed = probeAudioStreamDurationMs(zip, entry, ext)
                            if (probed > 0L && track.durationMs > probed * 2L) {
                                changed = true
                                correctedImpossible = true
                                track.copy(durationMs = probed)
                            } else {
                                track
                            }
                        } else {
                            track
                        }
                    }
                }
                if (!changed) return manifest
                val starts = AudiobookTimeline.trackGlobalStarts(updatedTracks)
                val total = updatedTracks.sumOf { it.durationMs.coerceAtLeast(0L) }
                val updatedChapters = manifest.chapters.map { ch ->
                    val t = updatedTracks.getOrNull(ch.trackIndex)
                    val tStart = starts.getOrElse(ch.trackIndex) { 0L }
                    val trackDur = t?.durationMs ?: ch.startMs
                    val endLocal = if (correctedImpossible && trackDur > 0L) {
                        trackDur.coerceAtLeast(ch.startMs)
                    } else if (ch.endMs > ch.startMs) {
                        ch.endMs
                    } else {
                        trackDur
                    }
                    ch.copy(
                        endMs = endLocal,
                        globalStartMs = tStart + ch.startMs,
                        globalEndMs = tStart + endLocal,
                    )
                }
                manifest.copy(
                    totalDurationMs = if (correctedImpossible) total else maxOf(manifest.totalDurationMs, total),
                    tracks = updatedTracks,
                    chapters = updatedChapters,
                )
            }
        } catch (_: Exception) {
            manifest
        }
    }

    internal fun probeAudioStreamDurationMs(zip: ZipFile, entry: ZipEntry, ext: String): Long {
        if (entry.size <= 0L) return 0L
        return try {
            when (ext.lowercase(Locale.ROOT)) {
                "mp3" -> zip.getInputStream(entry).use { input ->
                    Mp3Id3Metadata.estimateDurationFromStream(input, entry.size)
                }
                "wav" -> zip.getInputStream(entry).use { input ->
                    estimateWavDurationMs(input, entry.size)
                }
                "m4a", "m4b", "mp4" -> zip.getInputStream(entry).use { input ->
                    estimateMp4DurationMs(input, entry.size)
                }
                else -> 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun estimateMp4DurationMs(input: InputStream, entrySize: Long): Long {
        val hdr = ByteArray(8)
        var offset = 0L
        var boxes = 0
        while (boxes < 64 && (entrySize <= 0L || offset + 8L <= entrySize) && readFully(input, hdr, 0, 8)) {
            boxes++
            val size32 = ((hdr[0].toLong() and 0xFFL) shl 24) or
                ((hdr[1].toLong() and 0xFFL) shl 16) or
                ((hdr[2].toLong() and 0xFFL) shl 8) or
                (hdr[3].toLong() and 0xFFL)
            val boxType = String(hdr, 4, 4, Charsets.US_ASCII)
            var headerLen = 8L
            val boxSize = when (size32) {
                0L -> if (entrySize > offset) entrySize - offset else return 0L
                1L -> {
                    val ext = ByteArray(8)
                    if (!readFully(input, ext, 0, 8)) return 0L
                    headerLen = 16L
                    ((ext[0].toLong() and 0xFFL) shl 56) or
                        ((ext[1].toLong() and 0xFFL) shl 48) or
                        ((ext[2].toLong() and 0xFFL) shl 40) or
                        ((ext[3].toLong() and 0xFFL) shl 32) or
                        ((ext[4].toLong() and 0xFFL) shl 24) or
                        ((ext[5].toLong() and 0xFFL) shl 16) or
                        ((ext[6].toLong() and 0xFFL) shl 8) or
                        (ext[7].toLong() and 0xFFL)
                }
                else -> size32
            }
            if (boxSize < headerLen) return 0L
            val payloadSize = boxSize - headerLen
            if (boxType == "moov") {
                return scanMoovForMvhdDurationMs(input, payloadSize)
            }
            if (!skipFully(input, payloadSize)) return 0L
            offset += boxSize
        }
        return 0L
    }

    private fun scanMoovForMvhdDurationMs(input: InputStream, moovPayloadSize: Long): Long {
        val hdr = ByteArray(8)
        var pos = 0L
        var boxes = 0
        while (boxes < 64 && pos + 8L <= moovPayloadSize && readFully(input, hdr, 0, 8)) {
            boxes++
            val size32 = ((hdr[0].toLong() and 0xFFL) shl 24) or
                ((hdr[1].toLong() and 0xFFL) shl 16) or
                ((hdr[2].toLong() and 0xFFL) shl 8) or
                (hdr[3].toLong() and 0xFFL)
            val boxType = String(hdr, 4, 4, Charsets.US_ASCII)
            var headerLen = 8L
            val boxSize = when (size32) {
                0L -> moovPayloadSize - pos
                1L -> {
                    val ext = ByteArray(8)
                    if (!readFully(input, ext, 0, 8)) return 0L
                    headerLen = 16L
                    ((ext[0].toLong() and 0xFFL) shl 56) or
                        ((ext[1].toLong() and 0xFFL) shl 48) or
                        ((ext[2].toLong() and 0xFFL) shl 40) or
                        ((ext[3].toLong() and 0xFFL) shl 32) or
                        ((ext[4].toLong() and 0xFFL) shl 24) or
                        ((ext[5].toLong() and 0xFFL) shl 16) or
                        ((ext[6].toLong() and 0xFFL) shl 8) or
                        (ext[7].toLong() and 0xFFL)
                }
                else -> size32
            }
            if (boxSize < headerLen || pos + boxSize > moovPayloadSize) return 0L
            val payloadSize = boxSize - headerLen
            if (boxType == "mvhd") {
                val toRead = payloadSize.coerceAtMost(32L).toInt()
                if (toRead < 20) return 0L
                val buf = ByteArray(toRead)
                if (!readFully(input, buf, 0, toRead)) return 0L
                val version = buf[0].toInt() and 0xFF
                if (version == 0 && toRead >= 20) {
                    val timescale = ((buf[12].toLong() and 0xFFL) shl 24) or
                        ((buf[13].toLong() and 0xFFL) shl 16) or
                        ((buf[14].toLong() and 0xFFL) shl 8) or
                        (buf[15].toLong() and 0xFFL)
                    val duration = ((buf[16].toLong() and 0xFFL) shl 24) or
                        ((buf[17].toLong() and 0xFFL) shl 16) or
                        ((buf[18].toLong() and 0xFFL) shl 8) or
                        (buf[19].toLong() and 0xFFL)
                    if (timescale > 0L && duration > 0L && duration != 0xFFFFFFFFL) {
                        return (duration * 1000L) / timescale
                    }
                } else if (version == 1 && toRead >= 32) {
                    val timescale = ((buf[20].toLong() and 0xFFL) shl 24) or
                        ((buf[21].toLong() and 0xFFL) shl 16) or
                        ((buf[22].toLong() and 0xFFL) shl 8) or
                        (buf[23].toLong() and 0xFFL)
                    val duration = ((buf[24].toLong() and 0xFFL) shl 56) or
                        ((buf[25].toLong() and 0xFFL) shl 48) or
                        ((buf[26].toLong() and 0xFFL) shl 40) or
                        ((buf[27].toLong() and 0xFFL) shl 32) or
                        ((buf[28].toLong() and 0xFFL) shl 24) or
                        ((buf[29].toLong() and 0xFFL) shl 16) or
                        ((buf[30].toLong() and 0xFFL) shl 8) or
                        (buf[31].toLong() and 0xFFL)
                    if (timescale > 0L && duration > 0L && duration != -1L) {
                        return (duration * 1000L) / timescale
                    }
                }
                return 0L
            }
            if (!skipFully(input, payloadSize)) return 0L
            pos += boxSize
        }
        return 0L
    }

    private fun estimateWavDurationMs(input: InputStream, entrySize: Long = -1L): Long {
        val header = ByteArray(12)
        if (!readFully(input, header, 0, 12)) return 0L
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return 0L
        }
        var bytesRead = 12L
        var audioFormat = 0
        var byteRate = 0L
        var blockAlign = 0L
        var dataSize = -1L
        var dataStartOffset = -1L
        val chunkHeader = ByteArray(8)
        var chunksScanned = 0
        while (chunksScanned < 64 && readFully(input, chunkHeader, 0, 8)) {
            chunksScanned++
            bytesRead += 8L
            val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
            val chunkSize = ((chunkHeader[4].toLong() and 0xFFL)) or
                ((chunkHeader[5].toLong() and 0xFFL) shl 8) or
                ((chunkHeader[6].toLong() and 0xFFL) shl 16) or
                ((chunkHeader[7].toLong() and 0xFFL) shl 24)
            if (chunkSize < 0L) break
            when (chunkId) {
                "fmt " -> {
                    val toRead = chunkSize.coerceAtMost(64L).toInt()
                    val fmtBuf = ByteArray(toRead)
                    if (!readFully(input, fmtBuf, 0, toRead)) return 0L
                    bytesRead += toRead
                    if (toRead >= 12) {
                        audioFormat = (fmtBuf[0].toInt() and 0xFF) or ((fmtBuf[1].toInt() and 0xFF) shl 8)
                        byteRate = ((fmtBuf[8].toLong() and 0xFFL)) or
                            ((fmtBuf[9].toLong() and 0xFFL) shl 8) or
                            ((fmtBuf[10].toLong() and 0xFFL) shl 16) or
                            ((fmtBuf[11].toLong() and 0xFFL) shl 24)
                    }
                    if (toRead >= 14) {
                        blockAlign = ((fmtBuf[12].toLong() and 0xFFL)) or
                            ((fmtBuf[13].toLong() and 0xFFL) shl 8)
                    }
                    val remaining = chunkSize - toRead + (chunkSize and 1L)
                    if (remaining > 0L) {
                        if (!skipFully(input, remaining)) return 0L
                        bytesRead += remaining
                    }
                }
                "data" -> {
                    dataSize = chunkSize
                    dataStartOffset = bytesRead
                    if (byteRate > 0L) break
                    if (chunkSize == 0xFFFFFFFFL) break
                    val remaining = chunkSize + (chunkSize and 1L)
                    if (remaining > 0L) {
                        if (!skipFully(input, remaining)) break
                        bytesRead += remaining
                    }
                }
                else -> {
                    val remaining = chunkSize + (chunkSize and 1L)
                    if (remaining > 0L) {
                        if (!skipFully(input, remaining)) break
                        bytesRead += remaining
                    }
                }
            }
        }
        if (byteRate <= 0L || dataSize <= 0L || dataStartOffset < 0L) return 0L
        val effectiveDataSize = when {
            dataSize == 0xFFFFFFFFL -> {
                if (entrySize <= dataStartOffset) return 0L
                val isUncompressedPcm = audioFormat == 1 || audioFormat == 3 || audioFormat == 0xFFFE
                if (!isUncompressedPcm) return 0L
                val rem = entrySize - dataStartOffset
                if (blockAlign > 0L) (rem / blockAlign) * blockAlign else rem
            }
            entrySize > 0L && dataStartOffset + dataSize > entrySize -> return 0L
            else -> dataSize
        }
        if (effectiveDataSize <= 0L) return 0L
        return (effectiveDataSize * 1000L) / byteRate
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, len: Int): Boolean {
        var done = 0
        while (done < len) {
            val n = input.read(buf, offset + done, len - done)
            if (n <= 0) return false
            done += n
        }
        return true
    }

    private fun skipFully(input: InputStream, bytes: Long): Boolean {
        var remaining = bytes
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (n <= 0) return false
                remaining -= n
            }
        }
        return true
    }

    private sealed class TrackPayload(val entryPath: String) {
        class FromFile(entryPath: String, val file: File) : TrackPayload(entryPath)
        class FromZipEntry(entryPath: String, val zipFile: File, val zipEntryName: String) : TrackPayload(entryPath)
    }

    private fun writePackagedEpub(
        outputEpubFile: File,
        manifest: AudiobookManifest,
        trackSources: List<TrackPayload>,
        coverBytes: ByteArray?,
        coverMime: String?,
    ) {
        val coverExt = when (coverMime?.lowercase(Locale.ROOT)) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        val coverEntryPath = if (coverBytes != null && coverBytes.isNotEmpty()) "OEBPS/cover.$coverExt" else null

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputEpubFile), 65_536)).use { zos ->
            writeStoredBytes(zos, "mimetype", "application/epub+zip".toByteArray(Charsets.US_ASCII))
            writeDeflatedText(
                zos,
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
""",
            )
            val serializedManifest = AudiobookManifestJson.serialize(manifest)
            try {
                AudiobookManifestJson.parse(serializedManifest)
            } catch (e: Exception) {
                throw AudiobookImportException("Packaged audiobook manifest exceeds supported structural limits: ${e.message}", e)
            }
            writeDeflatedText(zos, AudiobookManifest.MANIFEST_ENTRY_PATH, serializedManifest)
            if (coverEntryPath != null && coverBytes != null) {
                writeStoredBytes(zos, coverEntryPath, coverBytes)
            }
            for (payload in trackSources) {
                when (payload) {
                    is TrackPayload.FromFile -> writeStoredFile(zos, payload.entryPath, payload.file)
                    is TrackPayload.FromZipEntry -> writeStoredZipEntry(zos, payload.entryPath, payload.zipFile, payload.zipEntryName)
                }
            }

            val chapters = manifest.chapters.ifEmpty {
                listOf(
                    AudiobookChapter(
                        index = 0,
                        title = manifest.title,
                        trackIndex = 0,
                        startMs = 0L,
                        endMs = manifest.totalDurationMs,
                        globalStartMs = 0L,
                        globalEndMs = manifest.totalDurationMs,
                        source = AudiobookChapterSource.SINGLE_FILE_FALLBACK,
                    ),
                )
            }

            val manifestItems = StringBuilder()
            val spineItems = StringBuilder()
            val navPoints = StringBuilder()
            if (coverEntryPath != null) {
                manifestItems.append("    <item id=\"cover-img\" href=\"cover.$coverExt\" media-type=\"${escapeXml(coverMime ?: "image/jpeg")}\" properties=\"cover-image\"/>\n")
            }

            chapters.forEachIndexed { idx, ch ->
                val chFile = String.format(Locale.US, "ch_%03d.xhtml", idx)
                val timeLabel = AudiobookTimeline.formatDurationMs(ch.globalStartMs)
                val xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>${escapeXml(ch.title)}</title></head>
<body>
  <h1>${escapeXml(ch.title)}</h1>
  <p>Audiobook chapter at $timeLabel</p>
</body>
</html>
"""
                writeDeflatedText(zos, "OEBPS/$chFile", xhtml)
                manifestItems.append("    <item id=\"ch$idx\" href=\"$chFile\" media-type=\"application/xhtml+xml\"/>\n")
                spineItems.append("    <itemref idref=\"ch$idx\"/>\n")
                navPoints.append(
                    """    <navPoint id="np-$idx" playOrder="${idx + 1}">
      <navLabel><text>${escapeXml(ch.title)}</text></navLabel>
      <content src="$chFile"/>
    </navPoint>
""",
                )
            }

            val coverMeta = if (coverEntryPath != null) "    <meta name=\"cover\" content=\"cover-img\"/>\n" else ""
            val opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:audiobook:${escapeXml(manifest.sourceFormat.wireValue)}</dc:identifier>
    <dc:title>${escapeXml(manifest.title)}</dc:title>
    <dc:creator>${escapeXml(manifest.author)}</dc:creator>
    <dc:language>und</dc:language>
    <meta name="holos:publication-kind" content="${AudiobookManifest.PUBLICATION_KIND}"/>
    <meta name="holos:audio-origin" content="${manifest.originAudioKind.wireValue}"/>
$coverMeta  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
$manifestItems  </manifest>
  <spine toc="ncx">
$spineItems  </spine>
</package>
"""
            writeDeflatedText(zos, "OEBPS/content.opf", opf)

            val ncx = """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <head><meta name="dtb:uid" content="urn:holos:audiobook"/></head>
  <docTitle><text>${escapeXml(manifest.title)}</text></docTitle>
  <navMap>
$navPoints  </navMap>
</ncx>
"""
            writeDeflatedText(zos, "OEBPS/toc.ncx", ncx)
        }
    }

    private fun writeStoredBytes(zos: ZipOutputStream, entryName: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }.value
        val entry = ZipEntry(entryName).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun writeStoredFile(zos: ZipOutputStream, entryName: String, file: File) {
        val crc = CRC32()
        val buf = ByteArray(65_536)
        var total = 0L
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                total += n
            }
        }
        val entry = ZipEntry(entryName).apply {
            method = ZipEntry.STORED
            size = total
            compressedSize = total
            this.crc = crc.value
        }
        zos.putNextEntry(entry)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                zos.write(buf, 0, n)
            }
        }
        zos.closeEntry()
    }

    private fun writeStoredZipEntry(zos: ZipOutputStream, entryName: String, sourceZipFile: File, sourceEntryName: String) {
        ZipFile(sourceZipFile).use { zip ->
            val srcEntry = zip.getEntry(sourceEntryName) ?: throw IOException("Missing source zip entry: $sourceEntryName")
            val crc = CRC32()
            val buf = ByteArray(65_536)
            var total = 0L
            zip.getInputStream(srcEntry).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    crc.update(buf, 0, n)
                    total += n
                }
            }
            val entry = ZipEntry(entryName).apply {
                method = ZipEntry.STORED
                size = total
                compressedSize = total
                this.crc = crc.value
            }
            zos.putNextEntry(entry)
            zip.getInputStream(srcEntry).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    zos.write(buf, 0, n)
                }
            }
            zos.closeEntry()
        }
    }

    private fun writeDeflatedText(zos: ZipOutputStream, entryName: String, text: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(text.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    internal fun isSupportedAudioEntryName(entryName: String): Boolean {
        val norm = normalizeEntryPath(entryName)
        if (norm.endsWith("/") || isUnsafePath(norm)) return false
        val base = norm.substringAfterLast('/')
        val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_AUDIO_EXTS
    }

    private fun selectW3cManifestEntryPath(entryPaths: Set<String>): String? {
        val candidates = entryPaths.filter { path ->
            path.substringAfterLast('/').lowercase(Locale.ROOT) in W3C_MANIFEST_NAMES
        }
        if (candidates.isEmpty()) return null
        val minDepth = candidates.minOf { path -> path.count { it == '/' } }
        val shallowest = candidates.filter { path -> path.count { it == '/' } == minDepth }
        if (shallowest.size > 1) {
            throw AudiobookImportException(
                "Ambiguous W3C audiobook archive: multiple manifests found (${shallowest.sorted().joinToString(", ")}).",
            )
        }
        return shallowest.single()
    }

    private fun normalizeEntryPath(raw: String): String {
        val replaced = raw.replace('\\', '/')
        if (replaced.endsWith("/")) return replaced.trimStart('/')
        return replaced.split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
    }

    private fun isUnsafePath(norm: String): Boolean {
        val segments = norm.split('/')
        return segments.any { it.startsWith("__MACOSX") || it.startsWith(".") || it == ".." }
    }

    internal fun resolveRelativeZipPath(baseDir: String, href: String): String {
        val rawPath = href.substringBefore('#').substringBefore('?')
        if (rawPath.isBlank()) return ""
        val normalizedRaw = rawPath.replace('\\', '/').trimStart('/')
        val out = ArrayList<String>()
        if (baseDir.isNotEmpty()) {
            for (seg in baseDir.replace('\\', '/').trim('/').split('/')) {
                if (seg.isNotEmpty() && seg != ".") out.add(seg)
            }
        }
        for (rawSeg in normalizedRaw.split('/')) {
            if (rawSeg.isEmpty()) continue
            val seg = percentDecodeUtf8Once(rawSeg)
            if (seg.indexOf('/') >= 0 || seg.indexOf('\\') >= 0 || seg.indexOf('\u0000') >= 0) {
                return ""
            }
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> {
                    if (out.isEmpty()) return ""
                    out.removeAt(out.lastIndex)
                }
                else -> out.add(seg)
            }
        }
        val joined = out.joinToString("/")
        if (joined.isEmpty() || isUnsafePath(joined)) return ""
        return joined
    }

    internal fun percentDecodeUtf8Once(raw: String): String {
        if ('%' !in raw) return raw
        val out = java.io.ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < raw.length) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            out.write(raw.substring(i, i + charCount).toByteArray(Charsets.UTF_8))
            i += charCount
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun detectTrackNumberGaps(sortedNames: List<String>): List<String> {
        val regex = Regex("(\\d+)(?!.*\\d)")
        val nums = sortedNames.mapNotNull { name ->
            val base = stripAudioExtension(name.substringAfterLast('/'))
            regex.find(base)?.groupValues?.get(1)?.toIntOrNull()
        }
        if (nums.size < 2 || nums.size != sortedNames.size) return emptyList()
        val gaps = mutableListOf<String>()
        for (i in 1 until nums.size) {
            val prev = nums[i - 1]
            val cur = nums[i]
            if (cur - prev > 1 && cur - prev <= 20) gaps.add("${prev + 1}..${cur - 1}")
        }
        return gaps
    }

    private fun stripAudioExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    private fun mimeFromAudioExt(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
        "m4b", "m4a", "mp4" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "opus" -> "audio/opus"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        else -> "application/octet-stream"
    }

    private fun mimeFromImagePath(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun escapeXml(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    val code = ch.code
                    if (code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
