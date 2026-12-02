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
    fun writeMetadata(inputMp4: File, outputM4b: File, spec: MetadataSpec) {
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

        return ParsedMetadata(
            majorBrand = majorBrand,
            title = title,
            artist = artist,
            album = album,
            comment = comment,
            encoder = encoder,
            chapters = chapters,
            freeformTags = freeform,
            durationMs = durationMs,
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
}
