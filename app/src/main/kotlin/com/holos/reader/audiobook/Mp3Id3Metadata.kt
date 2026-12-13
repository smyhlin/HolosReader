package com.holos.reader.audiobook

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * Pure-Kotlin ID3v2.3 / ID3v2.4 metadata, `CHAP`/`CTOC` chapter marker, `APIC` cover art,
 * and MPEG audio frame duration parser for local `.mp3` audiobooks (#214).
 */
object Mp3Id3Metadata {

    private const val MAX_ID3_TAG_BYTES = 16 * 1024 * 1024

    data class ChapterMark(
        val elementId: String,
        val startMs: Long,
        val endMs: Long,
        val title: String,
    )

    data class ParsedMp3(
        val title: String?,
        val artist: String?,
        val album: String?,
        val comment: String?,
        val chapters: List<ChapterMark>,
        val coverArtBytes: ByteArray?,
        val coverArtMimeType: String?,
        val durationMs: Long,
        val id3TagBytes: Long,
    )

    fun looksLikeMp3(header: ByteArray): Boolean {
        if (header.size >= 3 && header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
            return true
        }
        // Strict MPEG Layer III frame sync (excludes UTF-16LE BOM 0xFF 0xFE and invalid headers)
        if (header.size >= 4) {
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            val b2 = header[2].toInt() and 0xFF
            val versionBits = (b1 shr 3) and 0x03
            val layerBits = (b1 shr 1) and 0x03
            val bitrateIdx = (b2 shr 4) and 0x0F
            val sampleRateIdx = (b2 shr 2) and 0x03
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0 && versionBits != 1 && layerBits == 1 &&
                bitrateIdx in 1..14 && sampleRateIdx in 0..2
            ) {
                return true
            }
        }
        return false
    }

    fun readMetadata(file: File): ParsedMp3 {
        val fileLen = file.length()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var comment: String? = null
        var coverBytes: ByteArray? = null
        var coverMime: String? = null
        val chaptersById = LinkedHashMap<String, ChapterMark>()
        val ctocOrder = mutableListOf<String>()
        var id3TotalSize = 0L

        RandomAccessFile(file, "r").use { raf ->
            if (fileLen >= 10) {
                val hdr = ByteArray(10)
                raf.readFully(hdr)
                if (hdr[0] == 'I'.code.toByte() && hdr[1] == 'D'.code.toByte() && hdr[2] == '3'.code.toByte()) {
                    val versionMajor = hdr[3].toInt() and 0xFF
                    val flags = hdr[5].toInt() and 0xFF
                    val tagSize = readSyncsafeInt(hdr, 6)
                    val hasFooter = (flags and 0x10) != 0
                    id3TotalSize = 10L + tagSize.toLong() + (if (hasFooter) 10L else 0L)

                    if (tagSize > 0 && tagSize <= MAX_ID3_TAG_BYTES && 10L + tagSize <= fileLen && (versionMajor == 3 || versionMajor == 4)) {
                        val tagData = ByteArray(tagSize)
                        raf.readFully(tagData)
                        var pos = 0
                        // Skip extended header if present
                        if ((flags and 0x40) != 0 && tagData.size >= 4) {
                            val extSize = if (versionMajor == 4) readSyncsafeInt(tagData, 0) else readInt32(tagData, 0)
                            if (extSize > 0 && extSize < tagData.size) {
                                pos = if (versionMajor == 4) extSize else extSize + 4
                            }
                        }

                        while (pos + 10 <= tagData.size) {
                            val f0 = tagData[pos].toInt() and 0xFF
                            if (f0 == 0) break // padding
                            val frameId = String(tagData, pos, 4, Charsets.ISO_8859_1)
                            val frameSize = if (versionMajor == 4) readSyncsafeInt(tagData, pos + 4) else readInt32(tagData, pos + 4)
                            if (frameSize <= 0 || pos + 10 + frameSize > tagData.size) break
                            val frameStart = pos + 10
                            val frameEnd = frameStart + frameSize

                            when (frameId) {
                                "TIT2" -> title = decodeTextFrame(tagData, frameStart, frameEnd)
                                "TPE1" -> artist = decodeTextFrame(tagData, frameStart, frameEnd)
                                "TALB" -> album = decodeTextFrame(tagData, frameStart, frameEnd)
                                "COMM" -> if (comment == null) comment = decodeCommFrame(tagData, frameStart, frameEnd)
                                "APIC" -> if (coverBytes == null) {
                                    decodeApicFrame(tagData, frameStart, frameEnd)?.let { (mime, bytes) ->
                                        coverMime = mime
                                        coverBytes = bytes
                                    }
                                }
                                "CHAP" -> {
                                    decodeChapFrame(tagData, frameStart, frameEnd, versionMajor)?.let { ch ->
                                        chaptersById[ch.elementId] = ch
                                    }
                                }
                                "CTOC" -> {
                                    decodeCtocFrame(tagData, frameStart, frameEnd)?.let { ids ->
                                        if (ctocOrder.isEmpty()) ctocOrder.addAll(ids)
                                    }
                                }
                            }
                            pos = frameEnd
                        }
                    }
                }
            }

            val orderedChapters = if (ctocOrder.isNotEmpty()) {
                val out = mutableListOf<ChapterMark>()
                val used = HashSet<String>()
                for (id in ctocOrder) {
                    chaptersById[id]?.let {
                        out.add(it)
                        used.add(id)
                    }
                }
                for ((id, ch) in chaptersById) {
                    if (id !in used) out.add(ch)
                }
                out
            } else {
                chaptersById.values.sortedBy { it.startMs }
            }

            val audioOffset = id3TotalSize.coerceIn(0L, fileLen)
            val estimatedDuration = estimateMpegDurationMs(raf, audioOffset, fileLen)
            val maxChapterEnd = orderedChapters.maxOfOrNull { it.endMs } ?: 0L
            val durationMs = if (estimatedDuration > 0L) estimatedDuration else maxChapterEnd

            return ParsedMp3(
                title = title?.takeIf { it.isNotBlank() },
                artist = artist?.takeIf { it.isNotBlank() },
                album = album?.takeIf { it.isNotBlank() },
                comment = comment?.takeIf { it.isNotBlank() },
                chapters = orderedChapters,
                coverArtBytes = coverBytes,
                coverArtMimeType = coverMime,
                durationMs = durationMs,
                id3TagBytes = id3TotalSize,
            )
        }
    }

    private fun decodeChapFrame(data: ByteArray, start: Int, end: Int, versionMajor: Int): ChapterMark? {
        val nulIdx = indexOfZero(data, start, end)
        if (nulIdx < 0) return null
        val elementId = String(data, start, nulIdx - start, Charsets.ISO_8859_1)
        val headerStart = nulIdx + 1
        if (headerStart + 16 > end) return null
        val startMs = readUInt32(data, headerStart)
        val endMs = readUInt32(data, headerStart + 4)
        var subPos = headerStart + 16
        var chapterTitle: String? = null
        while (subPos + 10 <= end) {
            if (data[subPos].toInt() == 0) break
            val subId = String(data, subPos, 4, Charsets.ISO_8859_1)
            val subSize = if (versionMajor == 4) readSyncsafeInt(data, subPos + 4) else readInt32(data, subPos + 4)
            if (subSize <= 0 || subPos + 10 + subSize > end) break
            if (subId == "TIT2") {
                chapterTitle = decodeTextFrame(data, subPos + 10, subPos + 10 + subSize)
            }
            subPos += 10 + subSize
        }
        return ChapterMark(
            elementId = elementId,
            startMs = startMs,
            endMs = endMs.coerceAtLeast(startMs),
            title = chapterTitle?.takeIf { it.isNotBlank() } ?: elementId.ifBlank { "Chapter" },
        )
    }

    private fun decodeCtocFrame(data: ByteArray, start: Int, end: Int): List<String>? {
        val nulIdx = indexOfZero(data, start, end)
        if (nulIdx < 0 || nulIdx + 2 >= end) return null
        val flags = data[nulIdx + 1].toInt() and 0xFF
        val isTopLevel = (flags and 0x02) != 0
        if (!isTopLevel) return null
        val count = data[nulIdx + 2].toInt() and 0xFF
        var pos = nulIdx + 3
        val ids = ArrayList<String>(count)
        for (i in 0 until count) {
            val z = indexOfZero(data, pos, end)
            if (z < 0) break
            ids.add(String(data, pos, z - pos, Charsets.ISO_8859_1))
            pos = z + 1
        }
        return ids
    }

    private fun decodeTextFrame(data: ByteArray, start: Int, end: Int): String? {
        if (start >= end) return null
        val encoding = data[start].toInt() and 0xFF
        val payloadStart = start + 1
        if (payloadStart >= end) return null
        return decodeEncodedString(data, payloadStart, end, encoding).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeCommFrame(data: ByteArray, start: Int, end: Int): String? {
        if (start + 4 >= end) return null
        val encoding = data[start].toInt() and 0xFF
        var pos = start + 4 // skip encoding + 3-byte lang
        pos = skipNullTerminated(data, pos, end, encoding)
        if (pos >= end) return null
        return decodeEncodedString(data, pos, end, encoding).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeApicFrame(data: ByteArray, start: Int, end: Int): Pair<String, ByteArray>? {
        if (start + 4 >= end) return null
        val encoding = data[start].toInt() and 0xFF
        val mimeEnd = indexOfZero(data, start + 1, end)
        if (mimeEnd < 0 || mimeEnd + 2 >= end) return null
        val mime = String(data, start + 1, mimeEnd - (start + 1), Charsets.ISO_8859_1)
            .ifBlank { "image/jpeg" }
        val descStart = mimeEnd + 2 // skip NUL + picture type byte
        val imgStart = skipNullTerminated(data, descStart, end, encoding)
        if (imgStart >= end) return null
        val len = end - imgStart
        if (len <= 0 || len > 8 * 1024 * 1024) return null
        return mime to data.copyOfRange(imgStart, end)
    }

    private fun skipNullTerminated(data: ByteArray, start: Int, end: Int, encoding: Int): Int {
        return if (encoding == 1 || encoding == 2) {
            var p = start
            while (p + 1 < end) {
                if (data[p].toInt() == 0 && data[p + 1].toInt() == 0) return p + 2
                p += 2
            }
            end
        } else {
            val z = indexOfZero(data, start, end)
            if (z < 0) end else z + 1
        }
    }

    private fun decodeEncodedString(data: ByteArray, start: Int, end: Int, encoding: Int): String {
        val len = (end - start).coerceAtLeast(0)
        if (len == 0) return ""
        return when (encoding) {
            0 -> String(data, start, len, Charsets.ISO_8859_1)
            1 -> String(data, start, len, Charsets.UTF_16)
            2 -> String(data, start, len, Charset.forName("UTF-16BE"))
            3 -> String(data, start, len, Charsets.UTF_8)
            else -> String(data, start, len, Charsets.UTF_8)
        }
    }

    internal fun estimateDurationFromStream(input: java.io.InputStream, totalBytes: Long): Long {
        if (totalBytes < 4L) return 0L
        val head = ByteArray(10)
        val headRead = readUpTo(input, head, head.size)
        if (headRead < 4) return 0L

        var audioOffset = 0L
        var prefix = head.copyOf(headRead)
        if (headRead >= 10 &&
            head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() &&
            head[2] == '3'.code.toByte()
        ) {
            val flags = head[5].toInt() and 0xFF
            val tagSize = readSyncsafeInt(head, 6)
            val hasFooter = (flags and 0x10) != 0
            audioOffset = (10L + tagSize.toLong() + (if (hasFooter) 10L else 0L)).coerceIn(0L, totalBytes)
            val toSkip = (audioOffset - headRead.toLong()).coerceAtLeast(0L)
            skipExact(input, toSkip)
            prefix = ByteArray(0)
        }

        val audioBytes = (totalBytes - audioOffset).coerceAtLeast(0L)
        if (audioBytes < 4L) return 0L
        val scanLen = minOf(audioBytes, 16_384L).toInt()
        val buf = ByteArray(scanLen)
        var filled = 0
        if (prefix.isNotEmpty()) {
            val copyLen = minOf(prefix.size, scanLen)
            System.arraycopy(prefix, 0, buf, 0, copyLen)
            filled = copyLen
        }
        if (filled < scanLen) {
            filled += readUpTo(input, buf, scanLen - filled, offset = filled)
        }
        return estimateMpegDurationFromBuffer(buf, filled, audioBytes)
    }

    private fun readUpTo(input: java.io.InputStream, buf: ByteArray, len: Int, offset: Int = 0): Int {
        var total = 0
        while (total < len) {
            val n = input.read(buf, offset + total, len - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun skipExact(input: java.io.InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (n <= 0) break
                remaining -= n.toLong()
            }
        }
    }

    private fun estimateMpegDurationMs(raf: RandomAccessFile, audioOffset: Long, fileLen: Long): Long {
        val audioBytes = (fileLen - audioOffset).coerceAtLeast(0L)
        if (audioBytes < 4L) return 0L
        val scanLen = minOf(audioBytes, 16_384L).toInt()
        val buf = ByteArray(scanLen)
        raf.seek(audioOffset)
        raf.readFully(buf)
        return estimateMpegDurationFromBuffer(buf, scanLen, audioBytes)
    }

    private fun estimateMpegDurationFromBuffer(buf: ByteArray, scanLen: Int, audioBytes: Long): Long {
        // Find first valid MPEG1/2 Layer III frame header
        for (i in 0 until scanLen - 4) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            val b2 = buf[i + 2].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) continue
            val versionBits = (b1 shr 3) and 0x03
            val layerBits = (b1 shr 1) and 0x03
            val bitrateIdx = (b2 shr 4) and 0x0F
            val sampleRateIdx = (b2 shr 2) and 0x03
            if (versionBits == 1 || layerBits != 1 || bitrateIdx == 0 || bitrateIdx == 15 || sampleRateIdx == 3) continue

            val isMpeg1 = (versionBits == 3)
            val bitrateKbps = if (isMpeg1) MPEG1_L3_BITRATES[bitrateIdx] else MPEG2_L3_BITRATES[bitrateIdx]
            val sampleRate = when (versionBits) {
                3 -> MPEG1_SAMPLE_RATES[sampleRateIdx]
                2 -> MPEG2_SAMPLE_RATES[sampleRateIdx]
                0 -> MPEG25_SAMPLE_RATES[sampleRateIdx]
                else -> 0
            }
            if (bitrateKbps <= 0 || sampleRate <= 0) continue

            // Check Xing / Info VBR header inside first frame
            val channelMode = ((buf[i + 3].toInt() and 0xFF) shr 6) and 0x03
            val sideInfoSize = if (isMpeg1) {
                if (channelMode == 3) 17 else 32
            } else {
                if (channelMode == 3) 9 else 17
            }
            val xingPos = i + 4 + sideInfoSize
            if (xingPos + 12 <= scanLen) {
                val tag = String(buf, xingPos, 4, Charsets.ISO_8859_1)
                if (tag == "Xing" || tag == "Info") {
                    val xFlags = readInt32(buf, xingPos + 4)
                    if ((xFlags and 0x01) != 0) {
                        val frames = readUInt32(buf, xingPos + 8)
                        val samplesPerFrame = if (isMpeg1) 1152L else 576L
                        if (frames > 0L) {
                            return (frames * samplesPerFrame * 1000L) / sampleRate.toLong()
                        }
                    }
                }
            }

            // CBR estimate: durationMs = (audioBytes * 8) / bitrateKbps
            return (audioBytes * 8L) / bitrateKbps.toLong()
        }
        return 0L
    }

    private fun indexOfZero(data: ByteArray, start: Int, end: Int): Int {
        for (i in start until end) {
            if (data[i].toInt() == 0) return i
        }
        return -1
    }

    private fun readSyncsafeInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)

    private fun readInt32(data: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int

    private fun readUInt32(data: ByteArray, offset: Int): Long =
        readInt32(data, offset).toLong() and 0xFFFFFFFFL

    private val MPEG1_L3_BITRATES = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val MPEG2_L3_BITRATES = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val MPEG1_SAMPLE_RATES = intArrayOf(44100, 48000, 32000, 0)
    private val MPEG2_SAMPLE_RATES = intArrayOf(22050, 24000, 16000, 0)
    private val MPEG25_SAMPLE_RATES = intArrayOf(11025, 12000, 8000, 0)
}
