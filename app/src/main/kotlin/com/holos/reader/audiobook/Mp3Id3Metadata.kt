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
        var coverIsFront = false
        val chaptersById = LinkedHashMap<String, ChapterMark>()
        val ctocsById = LinkedHashMap<String, CtocEntry>()
        var rootCtocId: String? = null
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
                    val tagUnsync = (flags and 0x80) != 0
                    id3TotalSize = 10L + tagSize.toLong() + (if (hasFooter) 10L else 0L)

                    if (tagSize > 0 && tagSize <= MAX_ID3_TAG_BYTES && 10L + tagSize <= fileLen && (versionMajor == 3 || versionMajor == 4)) {
                        val rawTagData = ByteArray(tagSize)
                        raf.readFully(rawTagData)
                        val tagData = if (versionMajor == 3 && tagUnsync) deunsync(rawTagData, 0, rawTagData.size) else rawTagData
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
                            val formatFlags = tagData[pos + 9].toInt() and 0xFF
                            val frameStart = pos + 10
                            val frameEnd = frameStart + frameSize
                            pos = frameEnd

                            val payload: ByteArray
                            val pStart: Int
                            val pEnd: Int
                            if (versionMajor == 4 && (formatFlags != 0 || tagUnsync)) {
                                val normalized = normalizeId3v24FramePayload(tagData, frameStart, frameEnd, formatFlags, tagUnsync)
                                    ?: continue
                                payload = normalized
                                pStart = 0
                                pEnd = normalized.size
                            } else {
                                payload = tagData
                                pStart = frameStart
                                pEnd = frameEnd
                            }

                            when (frameId) {
                                "TIT2" -> title = decodeTextFrame(payload, pStart, pEnd, versionMajor)
                                "TPE1" -> artist = decodeTextFrame(payload, pStart, pEnd, versionMajor)
                                "TALB" -> album = decodeTextFrame(payload, pStart, pEnd, versionMajor)
                                "COMM" -> if (comment == null) comment = decodeCommFrame(payload, pStart, pEnd)
                                "APIC" -> {
                                    decodeApicFrame(payload, pStart, pEnd)?.let { (picType, mime, bytes) ->
                                        if (coverBytes == null || (!coverIsFront && picType == 3)) {
                                            coverMime = mime
                                            coverBytes = bytes
                                            if (picType == 3) coverIsFront = true
                                        }
                                    }
                                }
                                "CHAP" -> {
                                    decodeChapFrame(payload, pStart, pEnd, versionMajor)?.let { ch ->
                                        chaptersById[ch.elementId] = ch
                                    }
                                }
                                "CTOC" -> {
                                    decodeCtocFrame(payload, pStart, pEnd)?.let { ctoc ->
                                        ctocsById[ctoc.elementId] = ctoc
                                        if (ctoc.isTopLevel && rootCtocId == null) {
                                            rootCtocId = ctoc.elementId
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val orderedChapters = if (rootCtocId != null) {
                val out = mutableListOf<ChapterMark>()
                val usedChapters = HashSet<String>()
                val visitedCtocs = HashSet<String>()
                fun expandCtoc(ctocId: String) {
                    if (!visitedCtocs.add(ctocId)) return
                    val entry = ctocsById[ctocId] ?: return
                    for (childId in entry.childIds) {
                        val ch = chaptersById[childId]
                        if (ch != null) {
                            if (usedChapters.add(childId)) out.add(ch)
                        } else if (ctocsById.containsKey(childId)) {
                            expandCtoc(childId)
                        }
                    }
                }
                expandCtoc(rootCtocId!!)
                val remaining = chaptersById.values.filter { it.elementId !in usedChapters }.sortedBy { it.startMs }
                out.addAll(remaining)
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

    private data class CtocEntry(
        val elementId: String,
        val isTopLevel: Boolean,
        val childIds: List<String>,
    )

    private fun deunsync(data: ByteArray, start: Int, end: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream((end - start).coerceAtLeast(0))
        var i = start
        while (i < end) {
            val b = data[i].toInt() and 0xFF
            out.write(b)
            if (b == 0xFF && i + 1 < end && (data[i + 1].toInt() and 0xFF) == 0x00) {
                i += 2
            } else {
                i++
            }
        }
        return out.toByteArray()
    }

    private fun normalizeId3v24FramePayload(
        data: ByteArray,
        start: Int,
        end: Int,
        formatFlags: Int,
        tagUnsync: Boolean,
    ): ByteArray? {
        // Skip unsupported compression (0x08) or encryption (0x04)
        if ((formatFlags and 0x0C) != 0) return null
        val hasGrouping = (formatFlags and 0x40) != 0
        val hasUnsync = tagUnsync || (formatFlags and 0x02) != 0
        val hasDataLen = (formatFlags and 0x01) != 0

        val raw = if (hasUnsync) deunsync(data, start, end) else data.copyOfRange(start, end)
        var offset = 0
        if (hasGrouping) {
            if (offset + 1 > raw.size) return null
            offset += 1
        }
        if (hasDataLen) {
            if (offset + 4 > raw.size) return null
            val declaredLen = readSyncsafeInt(raw, offset)
            offset += 4
            if (declaredLen < 0 || raw.size - offset < declaredLen) return null
            return raw.copyOfRange(offset, offset + declaredLen)
        }
        return if (offset == 0) raw else raw.copyOfRange(offset, raw.size)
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
            val subFlags = data[subPos + 9].toInt() and 0xFF
            val subStart = subPos + 10
            val subEnd = subStart + subSize
            subPos = subEnd
            if (subId == "TIT2") {
                val subPayload: ByteArray
                val spStart: Int
                val spEnd: Int
                if (versionMajor == 4 && subFlags != 0) {
                    val norm = normalizeId3v24FramePayload(data, subStart, subEnd, subFlags, false) ?: continue
                    subPayload = norm; spStart = 0; spEnd = norm.size
                } else {
                    subPayload = data; spStart = subStart; spEnd = subEnd
                }
                chapterTitle = decodeTextFrame(subPayload, spStart, spEnd, versionMajor)
            }
        }
        return ChapterMark(
            elementId = elementId,
            startMs = startMs,
            endMs = endMs.coerceAtLeast(startMs),
            title = chapterTitle?.takeIf { it.isNotBlank() } ?: elementId.ifBlank { "Chapter" },
        )
    }

    private fun decodeCtocFrame(data: ByteArray, start: Int, end: Int): CtocEntry? {
        val nulIdx = indexOfZero(data, start, end)
        if (nulIdx < 0 || nulIdx + 2 >= end) return null
        val elementId = String(data, start, nulIdx - start, Charsets.ISO_8859_1)
        val flags = data[nulIdx + 1].toInt() and 0xFF
        val isTopLevel = (flags and 0x02) != 0
        val count = data[nulIdx + 2].toInt() and 0xFF
        var pos = nulIdx + 3
        val ids = ArrayList<String>(count)
        for (i in 0 until count) {
            val z = indexOfZero(data, pos, end)
            if (z < 0) break
            ids.add(String(data, pos, z - pos, Charsets.ISO_8859_1))
            pos = z + 1
        }
        return CtocEntry(elementId = elementId, isTopLevel = isTopLevel, childIds = ids)
    }

    private fun decodeTextFrame(data: ByteArray, start: Int, end: Int, versionMajor: Int = 3): String? {
        if (start >= end) return null
        val encoding = data[start].toInt() and 0xFF
        val payloadStart = start + 1
        if (payloadStart >= end) return null
        val decoded = decodeEncodedString(data, payloadStart, end, encoding)
        return if (versionMajor == 4 && '\u0000' in decoded) {
            decoded.split('\u0000')
                .map { it.trim('\uFEFF').trim() }
                .filter { it.isNotEmpty() }
                .joinToString(", ")
                .takeIf { it.isNotEmpty() }
        } else {
            decoded.trimEnd('\u0000').replace("\u0000", ", ").trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun decodeCommFrame(data: ByteArray, start: Int, end: Int): String? {
        if (start + 4 >= end) return null
        val encoding = data[start].toInt() and 0xFF
        var pos = start + 4 // skip encoding + 3-byte lang
        pos = skipNullTerminated(data, pos, end, encoding)
        if (pos >= end) return null
        return decodeEncodedString(data, pos, end, encoding).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeApicFrame(data: ByteArray, start: Int, end: Int): Triple<Int, String, ByteArray>? {
        if (start + 4 >= end) return null
        val encoding = data[start].toInt() and 0xFF
        val mimeEnd = indexOfZero(data, start + 1, end)
        if (mimeEnd < 0 || mimeEnd + 2 >= end) return null
        val mime = String(data, start + 1, mimeEnd - (start + 1), Charsets.ISO_8859_1)
            .ifBlank { "image/jpeg" }
        val picType = data[mimeEnd + 1].toInt() and 0xFF
        val descStart = mimeEnd + 2 // skip NUL + picture type byte
        val imgStart = skipNullTerminated(data, descStart, end, encoding)
        if (imgStart >= end) return null
        val len = end - imgStart
        if (len <= 0 || len > 8 * 1024 * 1024) return null
        return Triple(picType, mime, data.copyOfRange(imgStart, end))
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
        val firstEstimate = estimateMpegDurationFromBuffer(buf, filled, audioBytes)
        if (firstEstimate.exact) return firstEstimate.durationMs
        if (firstEstimate.firstFrameOffset < 0) return firstEstimate.durationMs
        // Check if bitrate varies across frames (VBR without Xing); if so, walk all MPEG frames in stream.
        return scanVbrOrCbrFromStream(buf, filled, firstEstimate.firstFrameOffset, firstEstimate.firstBitrateKbps, audioBytes, input)
            .takeIf { it > 0L } ?: firstEstimate.durationMs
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

    private data class InitialMpegEstimate(
        val durationMs: Long,
        val exact: Boolean,
        val firstFrameOffset: Int,
        val firstBitrateKbps: Int,
    )

    private data class MpegFrameHeader(
        val bitrateKbps: Int,
        val sampleRate: Int,
        val samplesPerFrame: Long,
        val frameSize: Int,
    )

    private fun parseMpegL3Header(buf: ByteArray, pos: Int): MpegFrameHeader? {
        if (pos + 4 > buf.size) return null
        val b0 = buf[pos].toInt() and 0xFF
        val b1 = buf[pos + 1].toInt() and 0xFF
        val b2 = buf[pos + 2].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val versionBits = (b1 shr 3) and 0x03
        val layerBits = (b1 shr 1) and 0x03
        val bitrateIdx = (b2 shr 4) and 0x0F
        val sampleRateIdx = (b2 shr 2) and 0x03
        val padding = (b2 shr 1) and 0x01
        if (versionBits == 1 || layerBits != 1 || bitrateIdx == 0 || bitrateIdx == 15 || sampleRateIdx == 3) return null
        val isMpeg1 = (versionBits == 3)
        val bitrateKbps = if (isMpeg1) MPEG1_L3_BITRATES[bitrateIdx] else MPEG2_L3_BITRATES[bitrateIdx]
        val sampleRate = when (versionBits) {
            3 -> MPEG1_SAMPLE_RATES[sampleRateIdx]
            2 -> MPEG2_SAMPLE_RATES[sampleRateIdx]
            0 -> MPEG25_SAMPLE_RATES[sampleRateIdx]
            else -> 0
        }
        if (bitrateKbps <= 0 || sampleRate <= 0) return null
        val samplesPerFrame = if (isMpeg1) 1152L else 576L
        val frameSize = ((if (isMpeg1) 144 else 72) * bitrateKbps * 1000) / sampleRate + padding
        if (frameSize < 4) return null
        return MpegFrameHeader(bitrateKbps, sampleRate, samplesPerFrame, frameSize)
    }

    private fun scanVbrOrCbrFromStream(
        initialBuf: ByteArray,
        initialFilled: Int,
        firstFrameOffset: Int,
        firstBitrateKbps: Int,
        audioBytes: Long,
        restStream: java.io.InputStream,
    ): Long {
        var window = ByteArray(maxOf(initialFilled, 65_536))
        System.arraycopy(initialBuf, 0, window, 0, initialFilled)
        var valid = initialFilled
        var pos = firstFrameOffset
        var totalDurationSec = 0.0
        var frameCount = 0
        var sawVariableBitrate = false
        var eof = false

        fun ensure(needed: Int): Boolean {
            if (pos + needed <= valid) return true
            if (eof) return false
            val rem = (valid - pos).coerceAtLeast(0)
            if (rem > 0 && pos > 0) System.arraycopy(window, pos, window, 0, rem)
            valid = rem
            pos = 0
            if (window.size < needed) window = window.copyOf(maxOf(window.size * 2, needed))
            while (valid < needed) {
                val n = restStream.read(window, valid, window.size - valid)
                if (n <= 0) {
                    eof = true
                    break
                }
                valid += n
            }
            return pos + needed <= valid
        }

        while (frameCount < 2_000_000) {
            if (!ensure(4)) break
            val hdr = parseMpegL3Header(window, pos)
            if (hdr == null) {
                // Stop if we hit ID3v1 tag at tail
                if (pos + 3 <= valid && window[pos] == 'T'.code.toByte() && window[pos + 1] == 'A'.code.toByte() && window[pos + 2] == 'G'.code.toByte()) {
                    break
                }
                pos++
                continue
            }
            if (!ensure(hdr.frameSize)) break
            if (hdr.bitrateKbps != firstBitrateKbps) sawVariableBitrate = true
            totalDurationSec += hdr.samplesPerFrame.toDouble() / hdr.sampleRate.toDouble()
            frameCount++
            pos += hdr.frameSize
            // Fast path: 64 consecutive identical-bitrate frames -> CBR
            if (!sawVariableBitrate && frameCount == 64 && !eof) {
                return (audioBytes * 8L) / firstBitrateKbps.toLong()
            }
        }
        return if (frameCount > 0) (totalDurationSec * 1000.0).toLong() else 0L
    }

    private fun estimateMpegDurationMs(raf: RandomAccessFile, audioOffset: Long, fileLen: Long): Long {
        val audioBytes = (fileLen - audioOffset).coerceAtLeast(0L)
        if (audioBytes < 4L) return 0L
        val scanLen = minOf(audioBytes, 16_384L).toInt()
        val buf = ByteArray(scanLen)
        raf.seek(audioOffset)
        raf.readFully(buf)
        val firstEstimate = estimateMpegDurationFromBuffer(buf, scanLen, audioBytes)
        if (firstEstimate.exact || firstEstimate.firstFrameOffset < 0) return firstEstimate.durationMs
        val restStream = object : java.io.InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
        }
        return scanVbrOrCbrFromStream(buf, scanLen, firstEstimate.firstFrameOffset, firstEstimate.firstBitrateKbps, audioBytes, restStream)
            .takeIf { it > 0L } ?: firstEstimate.durationMs
    }

    private fun estimateMpegDurationFromBuffer(buf: ByteArray, scanLen: Int, audioBytes: Long): InitialMpegEstimate {
        // Find first valid MPEG1/2 Layer III frame header
        for (i in 0 until scanLen - 4) {
            val hdr = parseMpegL3Header(buf, i) ?: continue
            val isMpeg1 = (((buf[i + 1].toInt() and 0xFF) shr 3) and 0x03) == 3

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
                        if (frames > 0L) {
                            return InitialMpegEstimate(
                                durationMs = (frames * hdr.samplesPerFrame * 1000L) / hdr.sampleRate.toLong(),
                                exact = true,
                                firstFrameOffset = i,
                                firstBitrateKbps = hdr.bitrateKbps,
                            )
                        }
                    }
                }
            }

            // CBR estimate: durationMs = (audioBytes * 8) / bitrateKbps
            return InitialMpegEstimate(
                durationMs = (audioBytes * 8L) / hdr.bitrateKbps.toLong(),
                exact = false,
                firstFrameOffset = i,
                firstBitrateKbps = hdr.bitrateKbps,
            )
        }
        return InitialMpegEstimate(0L, true, -1, 0)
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
