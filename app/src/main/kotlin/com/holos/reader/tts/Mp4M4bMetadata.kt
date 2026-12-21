package com.holos.reader.tts

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin MP4/M4B container metadata and Nero `chpl` chapter writer/reader (#224).
 *
 * Patches an existing MP4 file produced by Android `MediaMuxer`:
 * - Updates the `ftyp` major brand to `M4B ` (while preserving compatible brands).
 * - Writes `moov/udta/chpl` (Nero chapter list v1) preserving exact chapter order,
 *   100-ns start timestamps, and verbatim titles (including repeated titles).
 * - Writes `moov/udta/meta/ilst` standard iTunes atoms (`©nam`, `©ART`, `©alb`, `©cmt`, `©too`)
 *   plus `com.holos.reader` freeform (`----`) atoms for export scope, profile, effective voices,
 *   audio kind (`generated_tts`), timeline mode (`sequential`), and source chapter indices.
 * - Handles both `moov`-after-`mdat` (zero chunk-offset shift) and `moov`-before-`mdat`
 *   (automatically patches `stco`/`co64` chunk offsets).
 */
object Mp4M4bMetadata {

    const val FREEFORM_MEAN = "com.holos.reader"
    const val MAX_CHPL_CHAPTERS = 255

    data class ChapterMark(
        val startTime100ns: Long,
        val title: String,
    )

    data class MetadataSpec(
        val title: String,
        val artist: String,
        val album: String,
        val comment: String,
        val encoder: String = "HolosReader",
        val chapters: List<ChapterMark>,
        val freeformTags: Map<String, String>,
    )

    data class ParsedMetadata(
        val majorBrand: String,
        val title: String?,
        val artist: String?,
        val album: String?,
        val comment: String?,
        val encoder: String?,
        val chapters: List<ChapterMark>,
        val freeformTags: Map<String, String>,
        val durationMs: Long? = null,
        val coverArtBytes: ByteArray? = null,
        val coverArtMimeType: String? = null,
    )

    private data class TopBox(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int,
    )

    /**
     * Rewrites [inputMp4] into [outputM4b] with `M4B ` brand, `chpl` chapters, and `meta/ilst` tags.
     */
    fun writeMetadata(
        inputMp4: File,
        outputM4b: File,
        spec: MetadataSpec,
        cancelled: java.util.concurrent.atomic.AtomicBoolean? = null,
    ) {
        if (cancelled?.get() == true) return
        val boxes = scanTopLevelBoxes(inputMp4)
        val moovBox = boxes.firstOrNull { it.type == "moov" }
            ?: throw IOException("MP4 missing moov box")
        val mdatBox = boxes.firstOrNull { it.type == "mdat" }
            ?: throw IOException("MP4 missing mdat box")
        if (moovBox.size > 64L * 1024 * 1024) {
            throw IOException("MP4 moov box exceeds 64 MiB limit")
        }

        val moovBytes = ByteArray(moovBox.size.toInt())
        RandomAccessFile(inputMp4, "r").use { raf ->
            raf.seek(moovBox.offset)
            raf.readFully(moovBytes)
        }

        val udtaBox = buildUdtaBox(spec)
        val moovChildrenWithoutUdta = stripChildBoxes(
            parentPayload = moovBytes,
            startOffset = moovBox.headerSize,
            endOffset = moovBytes.size,
            excludeTypes = setOf("udta"),
        )
        val newMoovPayload = ByteArray(moovChildrenWithoutUdta.size + udtaBox.size)
        System.arraycopy(moovChildrenWithoutUdta, 0, newMoovPayload, 0, moovChildrenWithoutUdta.size)
        System.arraycopy(udtaBox, 0, newMoovPayload, moovChildrenWithoutUdta.size, udtaBox.size)

        val moovPrecedesMdat = moovBox.offset < mdatBox.offset
        val newMoovTotalSize = 8L + newMoovPayload.size.toLong()
        val delta = newMoovTotalSize - moovBox.size
        if (moovPrecedesMdat && delta != 0L) {
            patchChunkOffsets(newMoovPayload, 0, newMoovPayload.size, delta)
        }
        val newMoov = buildBox("moov", newMoovPayload)

        RandomAccessFile(inputMp4, "r").use { src ->
            outputM4b.outputStream().buffered(65536).use { out ->
                val buf = ByteArray(65536)
                for (box in boxes) {
                    if (cancelled?.get() == true) return
                    when (box.type) {
                        "ftyp" -> {
                            val ftypBytes = ByteArray(box.size.toInt())
                            src.seek(box.offset)
                            src.readFully(ftypBytes)
                            if (ftypBytes.size >= box.headerSize + 4) {
                                ftypBytes[box.headerSize] = 'M'.code.toByte()
                                ftypBytes[box.headerSize + 1] = '4'.code.toByte()
                                ftypBytes[box.headerSize + 2] = 'B'.code.toByte()
                                ftypBytes[box.headerSize + 3] = ' '.code.toByte()
                            }
                            out.write(ftypBytes)
                        }
                        "moov" -> out.write(newMoov)
                        else -> {
                            src.seek(box.offset)
                            var remaining = box.size
                            while (remaining > 0L) {
                                if (cancelled?.get() == true) return
                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val n = src.read(buf, 0, toRead)
                                if (n <= 0) throw IOException("Unexpected EOF copying box ${box.type}")
                                out.write(buf, 0, n)
                                remaining -= n
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Reads back `ftyp`, `chpl` chapters, and `meta/ilst` tags from an M4B/MP4 file.
     */
    fun readMetadata(file: File): ParsedMetadata {
        val boxes = scanTopLevelBoxes(file)
        var majorBrand = ""
        val ftyp = boxes.firstOrNull { it.type == "ftyp" }
        if (ftyp != null && ftyp.size >= ftyp.headerSize + 4) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(ftyp.offset + ftyp.headerSize)
                val b = ByteArray(4)
                raf.readFully(b)
                majorBrand = String(b, Charsets.US_ASCII)
            }
        }
        val moov = boxes.firstOrNull { it.type == "moov" }
            ?: throw IOException("MP4 missing moov box")
        val moovBytes = ByteArray(moov.size.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(moov.offset)
            raf.readFully(moovBytes)
        }

        val chapters = ArrayList<ChapterMark>()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var comment: String? = null
        var encoder: String? = null
        var durationMs: Long? = null
        var coverArtBytes: ByteArray? = null
        var coverArtMimeType: String? = null
        val freeform = LinkedHashMap<String, String>()

        forEachChildBox(moovBytes, moov.headerSize, moovBytes.size) { type, payloadStart, payloadEnd ->
            if (type == "mvhd") {
                durationMs = parseMvhdDurationMs(moovBytes, payloadStart, payloadEnd)
            } else if (type == "udta") {
                forEachChildBox(moovBytes, payloadStart, payloadEnd) { uType, uStart, uEnd ->
                    if (uType == "chpl") {
                        parseChpl(moovBytes, uStart, uEnd, chapters)
                    } else if (uType == "meta" && uEnd - uStart >= 4) {
                        // meta is a FullBox: 4 bytes version+flags, then children (hdlr, ilst)
                        forEachChildBox(moovBytes, uStart + 4, uEnd) { mType, mStart, mEnd ->
                            if (mType == "ilst") {
                                parseIlst(moovBytes, mStart, mEnd, freeform, { mime, bytes -> if (coverArtBytes == null) { coverArtMimeType = mime; coverArtBytes = bytes } }) { atomType, value ->
                                    when (atomType) {
                                        "\u00A9nam" -> title = value
                                        "\u00A9ART" -> artist = value
                                        "\u00A9alb" -> album = value
                                        "\u00A9cmt" -> comment = value
                                        "\u00A9too" -> encoder = value
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // R839: Read QuickTime chapter track when Nero chpl is absent or capped at 255 entries
        val qtChapters = parseQuickTimeChapters(file, moovBytes, moov.headerSize)
        val effectiveChapters = if (qtChapters.size > chapters.size) qtChapters else chapters

        // R874: For fragmented MP4s with mvhd duration == 0, compute duration from mvex/mehd or moof/trun
        var effectiveDurationMs = durationMs
        if (effectiveDurationMs == null || effectiveDurationMs <= 0L) {
            val fragDur = parseFragmentedDurationMs(file, boxes, moovBytes, moov.headerSize)
            if (fragDur != null && fragDur > 0L) effectiveDurationMs = fragDur
        }

        return ParsedMetadata(
            majorBrand = majorBrand,
            title = title,
            artist = artist,
            album = album,
            comment = comment,
            encoder = encoder,
            chapters = effectiveChapters,
            freeformTags = freeform,
            durationMs = effectiveDurationMs,
            coverArtBytes = coverArtBytes,
            coverArtMimeType = coverArtMimeType,
        )
    }

    private fun buildUdtaBox(spec: MetadataSpec): ByteArray {
        val out = ByteArrayOutputStream()
        if (spec.chapters.isNotEmpty()) {
            out.write(buildChplBox(spec.chapters.take(MAX_CHPL_CHAPTERS)))
        }
        out.write(buildMetaBox(spec))
        return buildBox("udta", out.toByteArray())
    }

    private fun buildChplBox(chapters: List<ChapterMark>): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        // Nero chpl v1: version=1, flags=0(3 bytes), reserved=0(4 bytes), count(1 byte)
        dos.writeByte(1)
        dos.writeByte(0)
        dos.writeByte(0)
        dos.writeByte(0)
        dos.writeInt(0)
        dos.writeByte(chapters.size.coerceIn(0, MAX_CHPL_CHAPTERS))
        for (ch in chapters) {
            dos.writeLong(ch.startTime100ns.coerceAtLeast(0L))
            val titleBytes = truncateUtf8(ch.title, 255)
            dos.writeByte(titleBytes.size)
            dos.write(titleBytes)
        }
        dos.flush()
        return buildBox("chpl", baos.toByteArray())
    }

    private fun buildMetaBox(spec: MetadataSpec): ByteArray {
        val ilstBaos = ByteArrayOutputStream()
        if (spec.title.isNotEmpty()) ilstBaos.write(buildIlstTextAtom(byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte()), spec.title))
        if (spec.artist.isNotEmpty()) ilstBaos.write(buildIlstTextAtom(byteArrayOf(0xA9.toByte(), 'A'.code.toByte(), 'R'.code.toByte(), 'T'.code.toByte()), spec.artist))
        if (spec.album.isNotEmpty()) ilstBaos.write(buildIlstTextAtom(byteArrayOf(0xA9.toByte(), 'a'.code.toByte(), 'l'.code.toByte(), 'b'.code.toByte()), spec.album))
        if (spec.encoder.isNotEmpty()) ilstBaos.write(buildIlstTextAtom(byteArrayOf(0xA9.toByte(), 't'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte()), spec.encoder))
        if (spec.comment.isNotEmpty()) ilstBaos.write(buildIlstTextAtom(byteArrayOf(0xA9.toByte(), 'c'.code.toByte(), 'm'.code.toByte(), 't'.code.toByte()), spec.comment))
        for ((key, value) in spec.freeformTags) {
            if (key.isNotEmpty() && value.isNotEmpty()) {
                ilstBaos.write(buildFreeformAtom(FREEFORM_MEAN, key, value))
            }
        }

        val hdlrPayload = ByteArrayOutputStream().apply {
            val d = DataOutputStream(this)
            d.writeInt(0) // version + flags
            d.writeInt(0) // pre_defined
            write("mdir".toByteArray(Charsets.US_ASCII))
            write("appl".toByteArray(Charsets.US_ASCII))
            write(ByteArray(9)) // reserved + empty name
            d.flush()
        }.toByteArray()

        val metaPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // FullBox version + flags
            write(buildBox("hdlr", hdlrPayload))
            write(buildBox("ilst", ilstBaos.toByteArray()))
        }.toByteArray()

        return buildBox("meta", metaPayload)
    }

    private fun buildIlstTextAtom(fourcc: ByteArray, text: String): ByteArray {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val dataPayload = ByteArray(8 + textBytes.size)
        // type = 1 (UTF-8), locale = 0
        dataPayload[3] = 1
        System.arraycopy(textBytes, 0, dataPayload, 8, textBytes.size)
        return buildBox(fourcc, buildBox("data", dataPayload))
    }

    private fun buildFreeformAtom(mean: String, name: String, value: String): ByteArray {
        val meanBytes = mean.toByteArray(Charsets.UTF_8)
        val meanPayload = ByteArray(4 + meanBytes.size)
        System.arraycopy(meanBytes, 0, meanPayload, 4, meanBytes.size)

        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val namePayload = ByteArray(4 + nameBytes.size)
        System.arraycopy(nameBytes, 0, namePayload, 4, nameBytes.size)

        val valBytes = value.toByteArray(Charsets.UTF_8)
        val dataPayload = ByteArray(8 + valBytes.size)
        dataPayload[3] = 1
        System.arraycopy(valBytes, 0, dataPayload, 8, valBytes.size)

        val body = ByteArrayOutputStream().apply {
            write(buildBox("mean", meanPayload))
            write(buildBox("name", namePayload))
            write(buildBox("data", dataPayload))
        }.toByteArray()
        return buildBox("----", body)
    }

    private fun buildBox(type: String, payload: ByteArray): ByteArray =
        buildBox(type.toByteArray(Charsets.ISO_8859_1), payload)

    private fun buildBox(fourcc: ByteArray, payload: ByteArray): ByteArray {
        require(fourcc.size == 4)
        val total = 8 + payload.size
        val out = ByteArray(total)
        ByteBuffer.wrap(out, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(total)
        System.arraycopy(fourcc, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun scanTopLevelBoxes(file: File): List<TopBox> {
        val result = ArrayList<TopBox>()
        val fileLen = file.length()
        RandomAccessFile(file, "r").use { raf ->
            var offset = 0L
            val hdr = ByteArray(8)
            val ext = ByteArray(8)
            while (offset + 8L <= fileLen) {
                raf.seek(offset)
                raf.readFully(hdr)
                val size32 = ByteBuffer.wrap(hdr, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
                val boxSize: Long
                val headerSize: Int
                when (size32) {
                    0L -> {
                        boxSize = fileLen - offset
                        headerSize = 8
                    }
                    1L -> {
                        if (offset + 16L > fileLen) throw IOException("Truncated extended MP4 box $type")
                        raf.readFully(ext)
                        boxSize = ByteBuffer.wrap(ext).order(ByteOrder.BIG_ENDIAN).long
                        headerSize = 16
                    }
                    else -> {
                        boxSize = size32
                        headerSize = 8
                    }
                }
                if (boxSize < headerSize || offset + boxSize > fileLen) {
                    throw IOException("Invalid MP4 box $type size=$boxSize at offset=$offset")
                }
                result.add(TopBox(type, offset, boxSize, headerSize))
                offset += boxSize
            }
        }
        return result
    }

    private fun stripChildBoxes(
        parentPayload: ByteArray,
        startOffset: Int,
        endOffset: Int,
        excludeTypes: Set<String>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = startOffset
        while (pos + 8 <= endOffset) {
            val size = readUInt32(parentPayload, pos).toInt()
            if (size < 8 || pos + size > endOffset) break
            val type = String(parentPayload, pos + 4, 4, Charsets.ISO_8859_1)
            if (type !in excludeTypes) {
                out.write(parentPayload, pos, size)
            }
            pos += size
        }
        return out.toByteArray()
    }

    private fun patchChunkOffsets(data: ByteArray, start: Int, end: Int, delta: Long) {
        val containers = setOf("trak", "mdia", "minf", "stbl")
        forEachChildBox(data, start, end) { type, payloadStart, payloadEnd ->
            when (type) {
                in containers -> patchChunkOffsets(data, payloadStart, payloadEnd, delta)
                "stco" -> {
                    if (payloadEnd - payloadStart >= 8) {
                        val count = readUInt32(data, payloadStart + 4).toInt()
                        var p = payloadStart + 8
                        for (i in 0 until count) {
                            if (p + 4 > payloadEnd) break
                            val oldVal = readUInt32(data, p)
                            val newVal = oldVal + delta
                            ByteBuffer.wrap(data, p, 4).order(ByteOrder.BIG_ENDIAN).putInt(newVal.toInt())
                            p += 4
                        }
                    }
                }
                "co64" -> {
                    if (payloadEnd - payloadStart >= 8) {
                        val count = readUInt32(data, payloadStart + 4).toInt()
                        var p = payloadStart + 8
                        for (i in 0 until count) {
                            if (p + 8 > payloadEnd) break
                            val oldVal = ByteBuffer.wrap(data, p, 8).order(ByteOrder.BIG_ENDIAN).long
                            ByteBuffer.wrap(data, p, 8).order(ByteOrder.BIG_ENDIAN).putLong(oldVal + delta)
                            p += 8
                        }
                    }
                }
            }
        }
    }

    private inline fun forEachChildBox(
        data: ByteArray,
        start: Int,
        end: Int,
        action: (type: String, payloadStart: Int, payloadEnd: Int) -> Unit,
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size = readUInt32(data, pos).toInt()
            if (size < 8 || pos + size > end) break
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            action(type, pos + 8, pos + size)
            pos += size
        }
    }

    private fun parseChpl(data: ByteArray, start: Int, end: Int, out: MutableList<ChapterMark>) {
        if (end - start < 9) return
        val version = data[start].toInt() and 0xFF
        val countPos = if (version == 1) start + 8 else start + 4
        if (countPos >= end) return
        val count = data[countPos].toInt() and 0xFF
        var pos = countPos + 1
        for (i in 0 until count) {
            if (pos + 9 > end) break
            val ts = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.BIG_ENDIAN).long
            val len = data[pos + 8].toInt() and 0xFF
            pos += 9
            if (pos + len > end) break
            val title = String(data, pos, len, Charsets.UTF_8)
            out.add(ChapterMark(ts, title))
            pos += len
        }
    }

    private fun parseMvhdDurationMs(data: ByteArray, start: Int, end: Int): Long? {
        if (end - start < 20) return null
        val version = data[start].toInt() and 0xFF
        return if (version == 1) {
            if (end - start < 32) return null
            val timescale = readUInt32(data, start + 20)
            val duration = ByteBuffer.wrap(data, start + 24, 8).order(ByteOrder.BIG_ENDIAN).long
            if (timescale > 0L && duration >= 0L) (duration * 1000L) / timescale else null
        } else {
            val timescale = readUInt32(data, start + 12)
            val duration = readUInt32(data, start + 16)
            if (timescale > 0L) (duration * 1000L) / timescale else null
        }
    }

    private fun parseIlst(
        data: ByteArray,
        start: Int,
        end: Int,
        freeform: MutableMap<String, String>,
        onCover: (mimeType: String, bytes: ByteArray) -> Unit = { _, _ -> },
        onStandard: (atomType: String, value: String) -> Unit,
    ) {
        forEachChildBox(data, start, end) { atomType, aStart, aEnd ->
            if (atomType == "----") {
                var name: String? = null
                var value: String? = null
                forEachChildBox(data, aStart, aEnd) { subType, sStart, sEnd ->
                    when (subType) {
                        "name" -> if (sEnd - sStart >= 4) name = String(data, sStart + 4, sEnd - sStart - 4, Charsets.UTF_8)
                        "data" -> if (sEnd - sStart >= 8) value = String(data, sStart + 8, sEnd - sStart - 8, Charsets.UTF_8)
                    }
                }
                val k = name
                val v = value
                if (k != null && v != null) freeform[k] = v
            } else if (atomType == "covr") {
                forEachChildBox(data, aStart, aEnd) { subType, sStart, sEnd ->
                    if (subType == "data" && sEnd - sStart > 8) {
                        val typeIndicator = readUInt32(data, sStart).toInt()
                        val mime = if (typeIndicator == 14) "image/png" else "image/jpeg"
                        val len = sEnd - (sStart + 8)
                        if (len in 1..(8 * 1024 * 1024)) onCover(mime, data.copyOfRange(sStart + 8, sEnd))
                    }
                }
            } else {
                forEachChildBox(data, aStart, aEnd) { subType, sStart, sEnd ->
                    if (subType == "data" && sEnd - sStart >= 8) {
                        onStandard(atomType, String(data, sStart + 8, sEnd - sStart - 8, Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL

    internal fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var end = maxBytes
        // Back up past UTF-8 continuation bytes (10xxxxxx)
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return raw.copyOf(end)
    }

    private fun parseQuickTimeChapters(file: File, moovBytes: ByteArray, moovHeaderSize: Int): List<ChapterMark> {
        // 1. Find chapter track ID referenced by tref/chap in any trak
        val chapTrackIds = LinkedHashSet<Long>()
        val traks = ArrayList<Pair<Int, Int>>()
        forEachChildBox(moovBytes, moovHeaderSize, moovBytes.size) { type, start, end ->
            if (type == "trak") {
                traks.add(start to end)
                forEachChildBox(moovBytes, start, end) { tType, tStart, tEnd ->
                    if (tType == "tref") {
                        forEachChildBox(moovBytes, tStart, tEnd) { rType, rStart, rEnd ->
                            if (rType == "chap" && rEnd - rStart >= 4) {
                                chapTrackIds.add(readUInt32(moovBytes, rStart))
                            }
                        }
                    }
                }
            }
        }
        if (chapTrackIds.isEmpty()) return emptyList()

        // 2. Locate the referenced chapter trak and extract mdhd timescale + stbl tables
        for ((tStart, tEnd) in traks) {
            var trackId = -1L
            var timescale = 0L
            var sttsRange: Pair<Int, Int>? = null
            var stszRange: Pair<Int, Int>? = null
            var stscRange: Pair<Int, Int>? = null
            var stcoRange: Pair<Int, Int>? = null
            var co64Range: Pair<Int, Int>? = null
            forEachChildBox(moovBytes, tStart, tEnd) { cType, cStart, cEnd ->
                when (cType) {
                    "tkhd" -> {
                        if (cEnd - cStart >= 24) {
                            val v = moovBytes[cStart].toInt() and 0xFF
                            trackId = if (v == 1 && cEnd - cStart >= 24) readUInt32(moovBytes, cStart + 20)
                            else readUInt32(moovBytes, cStart + 12)
                        }
                    }
                    "mdia" -> {
                        forEachChildBox(moovBytes, cStart, cEnd) { mType, mStart, mEnd ->
                            when (mType) {
                                "mdhd" -> {
                                    if (mEnd - mStart >= 20) {
                                        val v = moovBytes[mStart].toInt() and 0xFF
                                        timescale = if (v == 1 && mEnd - mStart >= 24) readUInt32(moovBytes, mStart + 20)
                                        else readUInt32(moovBytes, mStart + 12)
                                    }
                                }
                                "minf" -> {
                                    forEachChildBox(moovBytes, mStart, mEnd) { miType, miStart, miEnd ->
                                        if (miType == "stbl") {
                                            forEachChildBox(moovBytes, miStart, miEnd) { sType, sStart, sEnd ->
                                                when (sType) {
                                                    "stts" -> sttsRange = sStart to sEnd
                                                    "stsz" -> stszRange = sStart to sEnd
                                                    "stsc" -> stscRange = sStart to sEnd
                                                    "stco" -> stcoRange = sStart to sEnd
                                                    "co64" -> co64Range = sStart to sEnd
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (trackId !in chapTrackIds || timescale <= 0L) continue
            val stts = sttsRange ?: continue
            val stsz = stszRange ?: continue
            val stsc = stscRange ?: continue

            // Parse stts -> sample durations
            if (stts.second - stts.first < 8) continue
            val sttsCount = readUInt32(moovBytes, stts.first + 4).toInt().coerceAtMost(10_000)
            val sampleDurations = ArrayList<Long>()
            var p = stts.first + 8
            for (i in 0 until sttsCount) {
                if (p + 8 > stts.second) break
                val cnt = readUInt32(moovBytes, p).toInt().coerceAtMost(10_000)
                val delta = readUInt32(moovBytes, p + 4)
                repeat(cnt) { if (sampleDurations.size < 10_000) sampleDurations.add(delta) }
                p += 8
            }

            // Parse stsz -> sample sizes
            if (stsz.second - stsz.first < 12) continue
            val uniformSize = readUInt32(moovBytes, stsz.first + 4).toInt()
            val sampleCount = readUInt32(moovBytes, stsz.first + 8).toInt().coerceAtMost(10_000)
            val sampleSizes = IntArray(sampleCount)
            if (uniformSize > 0) {
                sampleSizes.fill(uniformSize)
            } else {
                var sp = stsz.first + 12
                for (i in 0 until sampleCount) {
                    if (sp + 4 > stsz.second) break
                    sampleSizes[i] = readUInt32(moovBytes, sp).toInt()
                    sp += 4
                }
            }

            // Parse stco / co64 -> chunk offsets
            val chunkOffsets = ArrayList<Long>()
            if (stcoRange != null && stcoRange!!.second - stcoRange!!.first >= 8) {
                val n = readUInt32(moovBytes, stcoRange!!.first + 4).toInt().coerceAtMost(10_000)
                var cp = stcoRange!!.first + 8
                for (i in 0 until n) {
                    if (cp + 4 > stcoRange!!.second) break
                    chunkOffsets.add(readUInt32(moovBytes, cp))
                    cp += 4
                }
            } else if (co64Range != null && co64Range!!.second - co64Range!!.first >= 8) {
                val n = readUInt32(moovBytes, co64Range!!.first + 4).toInt().coerceAtMost(10_000)
                var cp = co64Range!!.first + 8
                for (i in 0 until n) {
                    if (cp + 8 > co64Range!!.second) break
                    chunkOffsets.add(ByteBuffer.wrap(moovBytes, cp, 8).order(ByteOrder.BIG_ENDIAN).long)
                    cp += 8
                }
            }
            if (chunkOffsets.isEmpty()) continue

            // Parse stsc -> samples per chunk
            if (stsc.second - stsc.first < 8) continue
            val stscCount = readUInt32(moovBytes, stsc.first + 4).toInt().coerceAtMost(10_000)
            val stscEntries = ArrayList<Pair<Int, Int>>(stscCount)
            var scp = stsc.first + 8
            for (i in 0 until stscCount) {
                if (scp + 12 > stsc.second) break
                val firstChunk = readUInt32(moovBytes, scp).toInt()
                val spc = readUInt32(moovBytes, scp + 4).toInt()
                stscEntries.add(firstChunk to spc)
                scp += 12
            }
            if (stscEntries.isEmpty()) continue

            // Map each sample index to its file offset
            val sampleOffsets = LongArray(sampleCount) { -1L }
            var sIdx = 0
            for (cIdx in chunkOffsets.indices) {
                if (sIdx >= sampleCount) break
                val chunkNum1 = cIdx + 1
                var spc = stscEntries[0].second
                for (e in stscEntries) {
                    if (e.first <= chunkNum1) spc = e.second else break
                }
                var off = chunkOffsets[cIdx]
                for (k in 0 until spc) {
                    if (sIdx >= sampleCount) break
                    sampleOffsets[sIdx] = off
                    off += sampleSizes[sIdx].coerceAtLeast(0)
                    sIdx++
                }
            }

            // Read QuickTime text samples from file
            val result = ArrayList<ChapterMark>(sampleCount)
            val fileLen = file.length()
            RandomAccessFile(file, "r").use { raf ->
                var accTicks = 0L
                for (i in 0 until sampleCount) {
                    val off = sampleOffsets[i]
                    val sz = sampleSizes[i]
                    if (off < 0L || sz < 2 || off + sz > fileLen || sz > 65_536) {
                        accTicks += sampleDurations.getOrElse(i) { 0L }
                        continue
                    }
                    val buf = ByteArray(sz)
                    raf.seek(off)
                    raf.readFully(buf)
                    val textLen = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                    val safeLen = textLen.coerceIn(0, sz - 2)
                    val title = String(buf, 2, safeLen, Charsets.UTF_8).trim()
                    val start100ns = (accTicks * 10_000_000L) / timescale
                    result.add(ChapterMark(startTime100ns = start100ns, title = title.ifBlank { "Chapter ${i + 1}" }))
                    accTicks += sampleDurations.getOrElse(i) { 0L }
                }
            }
            if (result.isNotEmpty()) return result
        }
        return emptyList()
    }

    private fun parseFragmentedDurationMs(
        file: File,
        boxes: List<TopBox>,
        moovBytes: ByteArray,
        moovHeaderSize: Int,
    ): Long? {
        var mvhdTimescale = 0L
        var mehdDuration = 0L
        val trackTimescales = HashMap<Long, Long>()
        val trexDefaultDurations = HashMap<Long, Long>()
        var audioTrackId: Long? = null

        forEachChildBox(moovBytes, moovHeaderSize, moovBytes.size) { type, start, end ->
            when (type) {
                "mvhd" -> {
                    if (end - start >= 20) {
                        val v = moovBytes[start].toInt() and 0xFF
                        mvhdTimescale = if (v == 1 && end - start >= 24) readUInt32(moovBytes, start + 20)
                        else readUInt32(moovBytes, start + 12)
                    }
                }
                "mvex" -> {
                    forEachChildBox(moovBytes, start, end) { mType, mStart, mEnd ->
                        if (mType == "mehd" && mEnd - mStart >= 8) {
                            val v = moovBytes[mStart].toInt() and 0xFF
                            mehdDuration = if (v == 1 && mEnd - mStart >= 12) {
                                ByteBuffer.wrap(moovBytes, mStart + 4, 8).order(ByteOrder.BIG_ENDIAN).long
                            } else {
                                readUInt32(moovBytes, mStart + 4)
                            }
                        } else if (mType == "trex" && mEnd - mStart >= 24) {
                            val tid = readUInt32(moovBytes, mStart + 4)
                            val defDur = readUInt32(moovBytes, mStart + 12)
                            trexDefaultDurations[tid] = defDur
                        }
                    }
                }
                "trak" -> {
                    var tid = -1L
                    var ts = 0L
                    var isAudio = false
                    forEachChildBox(moovBytes, start, end) { tType, tStart, tEnd ->
                        if (tType == "tkhd" && tEnd - tStart >= 20) {
                            val v = moovBytes[tStart].toInt() and 0xFF
                            tid = if (v == 1 && tEnd - tStart >= 24) readUInt32(moovBytes, tStart + 20)
                            else readUInt32(moovBytes, tStart + 12)
                        } else if (tType == "mdia") {
                            forEachChildBox(moovBytes, tStart, tEnd) { mType, mStart, mEnd ->
                                if (mType == "mdhd" && mEnd - mStart >= 20) {
                                    val v = moovBytes[mStart].toInt() and 0xFF
                                    ts = if (v == 1 && mEnd - mStart >= 24) readUInt32(moovBytes, mStart + 20)
                                    else readUInt32(moovBytes, mStart + 12)
                                } else if (mType == "hdlr" && mEnd - mStart >= 12) {
                                    val hType = String(moovBytes, mStart + 8, 4, Charsets.ISO_8859_1)
                                    if (hType == "soun") isAudio = true
                                }
                            }
                        }
                    }
                    if (tid > 0L && ts > 0L) {
                        trackTimescales[tid] = ts
                        if (isAudio && audioTrackId == null) audioTrackId = tid
                    }
                }
            }
        }

        if (mehdDuration > 0L && mvhdTimescale > 0L) {
            return (mehdDuration * 1000L) / mvhdTimescale
        }

        val targetTrackId = audioTrackId ?: trackTimescales.keys.firstOrNull() ?: return null
        val targetTimescale = trackTimescales[targetTrackId] ?: return null
        if (targetTimescale <= 0L) return null

        val moofBoxes = boxes.filter { it.type == "moof" }
        if (moofBoxes.isEmpty()) return null

        var totalTicks = 0L
        RandomAccessFile(file, "r").use { raf ->
            for (moof in moofBoxes) {
                if (moof.size > 4L * 1024L * 1024L) continue
                val moofBytes = ByteArray(moof.size.toInt())
                raf.seek(moof.offset)
                raf.readFully(moofBytes)
                forEachChildBox(moofBytes, moof.headerSize, moofBytes.size) { tType, tStart, tEnd ->
                    if (tType == "traf") {
                        var trafTrackId = -1L
                        var defaultSampleDur = trexDefaultDurations[targetTrackId] ?: 0L
                        val truns = ArrayList<Pair<Int, Int>>()
                        forEachChildBox(moofBytes, tStart, tEnd) { cType, cStart, cEnd ->
                            if (cType == "tfhd" && cEnd - cStart >= 8) {
                                val flags = ((moofBytes[cStart + 1].toInt() and 0xFF) shl 16) or
                                    ((moofBytes[cStart + 2].toInt() and 0xFF) shl 8) or
                                    (moofBytes[cStart + 3].toInt() and 0xFF)
                                trafTrackId = readUInt32(moofBytes, cStart + 4)
                                var p = cStart + 8
                                if ((flags and 0x000001) != 0) p += 8 // base-data-offset
                                if ((flags and 0x000002) != 0) p += 4 // sample-description-index
                                if ((flags and 0x000008) != 0 && p + 4 <= cEnd) {
                                    defaultSampleDur = readUInt32(moofBytes, p)
                                }
                            } else if (cType == "trun") {
                                truns.add(cStart to cEnd)
                            }
                        }
                        if (trafTrackId == targetTrackId) {
                            for ((rStart, rEnd) in truns) {
                                if (rEnd - rStart < 8) continue
                                val flags = ((moofBytes[rStart + 1].toInt() and 0xFF) shl 16) or
                                    ((moofBytes[rStart + 2].toInt() and 0xFF) shl 8) or
                                    (moofBytes[rStart + 3].toInt() and 0xFF)
                                val sampleCount = readUInt32(moofBytes, rStart + 4).toInt().coerceAtMost(100_000)
                                var p = rStart + 8
                                if ((flags and 0x000001) != 0) p += 4 // data-offset
                                if ((flags and 0x000004) != 0) p += 4 // first-sample-flags
                                val hasDur = (flags and 0x000100) != 0
                                val hasSize = (flags and 0x000200) != 0
                                val hasFlags = (flags and 0x000400) != 0
                                val hasCto = (flags and 0x000800) != 0
                                if (!hasDur) {
                                    totalTicks += sampleCount.toLong() * defaultSampleDur
                                } else {
                                    for (i in 0 until sampleCount) {
                                        if (p + 4 > rEnd) break
                                        totalTicks += readUInt32(moofBytes, p)
                                        p += 4
                                        if (hasSize) p += 4
                                        if (hasFlags) p += 4
                                        if (hasCto) p += 4
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return if (totalTicks > 0L) (totalTicks * 1000L) / targetTimescale else null
    }
}
