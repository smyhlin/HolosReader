package com.holos.reader.remote

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

internal data class OggPacketEvent(
    val payload: ByteArray,
    val pageGranulePos: Long,
    val isLastOnPage: Boolean,
    val isEosPage: Boolean,
)

/** Incremental RFC 3533 Ogg page demuxer for live streaming Ogg Opus responses. */
internal object OggPageStreamDemuxer {
    private const val MAX_PACKET_BYTES = 128 * 1024

    fun demux(
        input: InputStream,
        cancel: ReaderRequestCancellation,
        onPacket: (OggPacketEvent) -> Unit,
    ): Long {
        var totalBytes = 0L
        fun readExact(buf: ByteArray, off: Int, len: Int): Boolean {
            var read = 0
            while (read < len) {
                cancel.check()
                val n = input.read(buf, off + read, len - read)
                cancel.check()
                if (n < 0) {
                    if (read == 0) return false
                    throw EOFException("Truncated Ogg page")
                }
                read += n
                totalBytes += n
            }
            return true
        }

        val header = ByteArray(27)
        val lacing = ByteArray(255)
        val segBuf = ByteArray(255)
        val packet = ByteArrayOutputStream(1024)
        var sawBos = false
        var sawEos = false

        while (true) {
            if (!readExact(header, 0, 27)) break
            if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() ||
                header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()
            ) throw IOException("Invalid Ogg capture pattern")
            if (header[4].toInt() != 0) throw IOException("Unsupported Ogg version")
            val headerType = header[5].toInt() and 0xFF
            val isCont = (headerType and 0x01) != 0
            val isBos = (headerType and 0x02) != 0
            val isEos = (headerType and 0x04) != 0
            if (isBos) sawBos = true
            if (!sawBos) throw IOException("Missing Ogg BOS page")
            if (!isCont && packet.size() > 0) throw IOException("Unterminated Ogg packet")

            var granule = 0L
            for (i in 0 until 8) {
                granule = granule or ((header[6 + i].toLong() and 0xFFL) shl (8 * i))
            }
            val numSegs = header[26].toInt() and 0xFF
            if (numSegs > 0 && !readExact(lacing, 0, numSegs)) {
                throw EOFException("Truncated Ogg segment table")
            }
            for (i in 0 until numSegs) {
                val segLen = lacing[i].toInt() and 0xFF
                if (segLen > 0) {
                    if (!readExact(segBuf, 0, segLen)) throw EOFException("Truncated Ogg segment")
                    if (packet.size() + segLen > MAX_PACKET_BYTES) throw IOException("Ogg packet exceeds bound")
                    packet.write(segBuf, 0, segLen)
                }
                if (segLen < 255) {
                    val data = packet.toByteArray()
                    packet.reset()
                    onPacket(OggPacketEvent(data, granule, i == numSegs - 1, isEos))
                }
            }
            if (isEos) {
                sawEos = true
                break
            }
        }
        if (!sawBos || !sawEos) throw IOException("Incomplete Ogg stream")
        return totalBytes
    }
}

internal data class OggOpusDecodeSummary(
    val wireBytes: Long,
    val decodedFrames48k: Long,
    val emittedTargetFrames: Long,
    val preSkip48k: Int,
    val finalGranulePos: Long,
)

/**
 * Packet-level 48 kHz mono PCM16LE Opus decoder seam. Production uses Android's platform
 * [MediaCodec]; JVM unit tests can supply a deterministic in-process decoder while still
 * exercising the full RFC 3533/7845 demuxer, pre-skip, end-trim, and resampling pipeline.
 */
internal interface OpusPacketDecoder : AutoCloseable {
    fun configureAndStart(opusHead: ByteArray)
    fun decodePacket(packet: ByteArray, cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit)
    fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit)
}

internal class MediaCodecOpusPacketDecoder(
    private val createCodec: () -> MediaCodec = OggOpusLiveDecoder::createDecoder,
) : OpusPacketDecoder {
    private var codec: MediaCodec? = null
    private var ptsUs = 0L
    private var sawOutputEos = false

    private inline fun <T> codecOperation(operation: () -> T): T = try {
        operation()
    } catch (error: IllegalStateException) {
        // MediaCodec.CodecException is an IllegalStateException.
        throw IOException("Opus codec operation failed", error)
    } catch (error: IllegalArgumentException) {
        throw IOException("Opus codec rejected its configuration or buffer", error)
    }

    override fun configureAndStart(opusHead: ByteArray) {
        val mc = codecOperation { createCodec() }
        codec = mc
        val csdHead = opusHead.copyOf()
        csdHead[10] = 0
        csdHead[11] = 0
        val zero8 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0L).array()
        val preroll8 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(80_000_000L).array()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csdHead))
            setByteBuffer("csd-1", ByteBuffer.wrap(zero8))
            setByteBuffer("csd-2", ByteBuffer.wrap(preroll8))
        }
        codecOperation {
            mc.configure(format, null, null, 0)
            mc.start()
        }
    }

    private fun drainOutput(mc: MediaCodec, untilEos: Boolean, cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
        if (sawOutputEos) return
        val info = MediaCodec.BufferInfo()
        val deadlineNs = System.nanoTime() + 10_000_000_000L
        while (!sawOutputEos) {
            cancel.check()
            val timeoutUs = if (untilEos) 10_000L else 0L
            val outIdx = codecOperation { mc.dequeueOutputBuffer(info, timeoutUs) }
            if (outIdx >= 0) {
                if (info.size > 0) {
                    val buf = codecOperation { mc.getOutputBuffer(outIdx) }
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        buf.get(chunk)
                        onPcm48kBytes(chunk, chunk.size)
                    }
                }
                codecOperation { mc.releaseOutputBuffer(outIdx, false) }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    sawOutputEos = true
                    break
                }
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) break
                if (System.nanoTime() >= deadlineNs) throw IOException("MediaCodec Opus drain timeout")
            }
        }
    }

    private fun queuePacket(mc: MediaCodec, data: ByteArray, eos: Boolean, cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
        while (true) {
            cancel.check()
            val inIdx = codecOperation { mc.dequeueInputBuffer(10_000L) }
            if (inIdx >= 0) {
                val buf = codecOperation { mc.getInputBuffer(inIdx) } ?: throw IOException("Missing MediaCodec input buffer")
                buf.clear()
                if (data.size > buf.remaining()) throw IOException("Opus packet exceeds codec input capacity")
                buf.put(data)
                val flags = if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codecOperation { mc.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags) }
                ptsUs += 20_000L
                break
            }
            drainOutput(mc, untilEos = false, cancel = cancel, onPcm48kBytes = onPcm48kBytes)
        }
        drainOutput(mc, untilEos = false, cancel = cancel, onPcm48kBytes = onPcm48kBytes)
    }

    override fun decodePacket(packet: ByteArray, cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
        val mc = codec ?: throw IOException("Opus decoder not initialized")
        queuePacket(mc, packet, eos = false, cancel = cancel, onPcm48kBytes = onPcm48kBytes)
    }

    override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {
        val mc = codec ?: throw IOException("Opus decoder not initialized")
        // Signal EOS via a dedicated 0-byte input buffer for Codec2 (API 31+ c2.android.opus.decoder) compatibility.
        queuePacket(mc, ByteArray(0), eos = true, cancel = cancel, onPcm48kBytes = onPcm48kBytes)
        drainOutput(mc, untilEos = true, cancel = cancel, onPcm48kBytes = onPcm48kBytes)
    }

    override fun close() {
        codec?.let { mc ->
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
        codec = null
    }
}

/**
 * Streams an RFC 7845 Ogg Opus mono HTTP response through Android's platform MediaCodec
 * ("audio/opus"), honoring exact pre-skip and final granulepos end-trimming.
 */
internal object OggOpusLiveDecoder {
    fun createDecoder(): MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)

    fun createMediaCodecPacketDecoder(createCodec: () -> MediaCodec = ::createDecoder): OpusPacketDecoder =
        MediaCodecOpusPacketDecoder(createCodec)

    @Volatile
    private var cachedAvailable: Boolean? = null

    fun isOpusDecoderAvailable(): Boolean {
        cachedAvailable?.let { return it }
        val found = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_OPUS, ignoreCase = true) }
            }
        }.getOrDefault(false)
        cachedAvailable = found
        return found
    }

    fun decodeStream(
        input: InputStream,
        targetSampleRate: Int,
        cancel: ReaderRequestCancellation,
        createCodec: () -> MediaCodec = ::createDecoder,
        createPacketDecoder: () -> OpusPacketDecoder = { createMediaCodecPacketDecoder(createCodec) },
        onPcm: (FloatArray) -> Unit,
    ): OggOpusDecodeSummary {
        require(targetSampleRate == 24000 || targetSampleRate == 48000) {
            "Unsupported target sample rate: $targetSampleRate"
        }
        var packetDecoder: OpusPacketDecoder? = null
        var headInfo: OpusHeadInfo? = null
        var sawTags = false
        var packetIndex = 0
        var skipRemaining48k = 0L
        var emitted48k = 0L
        var emittedTarget = 0L
        var targetPresentation48k = Long.MAX_VALUE
        var finalGranulePos = -1L
        var hasCarry = false
        var carrySample = 0

        fun emitDecoded48k(rawBytes: ByteArray, size: Int) {
            val totalSamples = size / 2
            if (totalSamples <= 0) return
            var startIdx = 0
            if (skipRemaining48k > 0L) {
                val toSkip = minOf(skipRemaining48k, totalSamples.toLong()).toInt()
                skipRemaining48k -= toSkip
                startIdx += toSkip
            }
            if (startIdx >= totalSamples) return
            val remainingAllowed = (targetPresentation48k - emitted48k).coerceAtLeast(0L)
            if (remainingAllowed <= 0L) return
            val count48k = minOf((totalSamples - startIdx).toLong(), remainingAllowed).toInt()
            if (count48k <= 0) return
            emitted48k += count48k

            if (targetSampleRate == 48000) {
                val out = FloatArray(count48k) { i ->
                    val off = (startIdx + i) * 2
                    val s = (rawBytes[off].toInt() and 0xFF) or (rawBytes[off + 1].toInt() shl 8)
                    s / 32768f
                }
                emittedTarget += out.size
                onPcm(out)
            } else {
                val outCap = (count48k + if (hasCarry) 1 else 0) / 2
                if (outCap == 0) {
                    val off = startIdx * 2
                    carrySample = (rawBytes[off].toInt() and 0xFF) or (rawBytes[off + 1].toInt() shl 8)
                    hasCarry = true
                    return
                }
                val out = FloatArray(outCap)
                var outPos = 0
                for (i in 0 until count48k) {
                    val off = (startIdx + i) * 2
                    val s = (rawBytes[off].toInt() and 0xFF) or (rawBytes[off + 1].toInt() shl 8)
                    if (!hasCarry) {
                        carrySample = s
                        hasCarry = true
                    } else {
                        out[outPos++] = ((carrySample + s) * 0.5f) / 32768f
                        hasCarry = false
                    }
                }
                if (outPos > 0) {
                    val slice = if (outPos == out.size) out else out.copyOf(outPos)
                    emittedTarget += slice.size
                    onPcm(slice)
                }
            }
        }

        try {
            val wireBytes = OggPageStreamDemuxer.demux(input, cancel) { ev ->
                when (packetIndex++) {
                    0 -> {
                        val parsed = OggOpusHeaderParser.parseOpusHead(ev.payload)
                            ?: throw IOException("Invalid OpusHead packet")
                        if (parsed.channels != 1) throw IOException("Unsupported Opus channel count: ${parsed.channels}")
                        headInfo = parsed
                        skipRemaining48k = parsed.preSkip48k.toLong()
                        val decoder = createPacketDecoder()
                        packetDecoder = decoder
                        decoder.configureAndStart(ev.payload)
                    }
                    1 -> {
                        if (ev.payload.size < 8 || String(ev.payload, 0, 8, Charsets.US_ASCII) != "OpusTags") {
                            throw IOException("Invalid OpusTags packet")
                        }
                        sawTags = true
                    }
                    else -> {
                        val decoder = packetDecoder ?: throw IOException("Opus decoder not initialized")
                        val head = headInfo ?: throw IOException("Missing OpusHead")
                        if (ev.isEosPage && ev.pageGranulePos >= 0L) {
                            finalGranulePos = ev.pageGranulePos
                            targetPresentation48k = OggOpusHeaderParser.presentationFrames48k(ev.pageGranulePos, head.preSkip48k)
                        }
                        decoder.decodePacket(ev.payload, cancel, ::emitDecoded48k)
                    }
                }
            }
            val decoder = packetDecoder ?: throw IOException("Empty Ogg Opus stream")
            val head = headInfo ?: throw IOException("Missing OpusHead")
            if (!sawTags || finalGranulePos < 0L) throw IOException("Incomplete Ogg Opus stream")
            decoder.finish(cancel, ::emitDecoded48k)
            if (targetSampleRate == 24000 && hasCarry) {
                emittedTarget += 1
                onPcm(floatArrayOf(carrySample / 32768f))
                hasCarry = false
            }
            if (emittedTarget <= 0L) throw IOException("Ogg Opus stream produced zero audio frames")
            if (targetPresentation48k != Long.MAX_VALUE && emitted48k < targetPresentation48k) {
                throw IOException("Truncated Ogg Opus stream: decoded=$emitted48k expected=$targetPresentation48k")
            }
            return OggOpusDecodeSummary(
                wireBytes = wireBytes,
                decodedFrames48k = emitted48k,
                emittedTargetFrames = emittedTarget,
                preSkip48k = head.preSkip48k,
                finalGranulePos = finalGranulePos,
            )
        } finally {
            packetDecoder?.let { decoder -> runCatching { decoder.close() } }
        }
    }

    internal interface WavHeaderWriter : AutoCloseable {
        fun seek(position: Long)
        fun write(bytes: ByteArray)
        fun sync()
    }

    private class RandomAccessWavHeaderWriter(file: File) : WavHeaderWriter {
        private val raf = RandomAccessFile(file, "rw")

        override fun seek(position: Long) {
            raf.seek(position)
        }

        override fun write(bytes: ByteArray) {
            raf.write(bytes)
        }

        override fun sync() {
            raf.fd.sync()
        }

        override fun close() {
            raf.close()
        }
    }

    private inline fun <T> storageIo(operation: () -> T): T = try {
        operation()
    } catch (e: IOException) {
        throw ReaderLocalStorageException(e)
    }

    /**
     * Decodes a downloaded RFC 7845 Ogg Opus file into a standard mono PCM16 RIFF/WAVE file
     * at [targetSampleRate], honoring exact pre-skip and final granulepos end-trimming (#152).
     */
    fun decodeToWavFile(
        oggFile: File,
        wavFile: File,
        targetSampleRate: Int,
        cancel: ReaderRequestCancellation,
        createCodec: () -> MediaCodec = ::createDecoder,
    ): OggOpusDecodeSummary = decodeToWavFileWithSeams(
        oggFile = oggFile,
        wavFile = wavFile,
        targetSampleRate = targetSampleRate,
        cancel = cancel,
        createPacketDecoder = { createMediaCodecPacketDecoder(createCodec) },
    )

    internal fun decodeToWavFileWithSeams(
        oggFile: File,
        wavFile: File,
        targetSampleRate: Int,
        cancel: ReaderRequestCancellation,
        createPacketDecoder: () -> OpusPacketDecoder,
        openOutput: (File) -> OutputStream = { FileOutputStream(it) },
        openHeaderWriter: (File) -> WavHeaderWriter = ::RandomAccessWavHeaderWriter,
        maxDataBytes: Long = 256L * 1024 * 1024,
    ): OggOpusDecodeSummary {
        require(targetSampleRate == 24000 || targetSampleRate == 48000) {
            "Unsupported target sample rate: $targetSampleRate"
        }
        var dataBytes = 0L
        val summary: OggOpusDecodeSummary
        val fos = storageIo { openOutput(wavFile) }
        var out: BufferedOutputStream? = null
        var primary: Throwable? = null
        try {
            val buffered = BufferedOutputStream(fos, 64 * 1024)
            out = buffered
            storageIo { buffered.write(wavHeader(targetSampleRate, 0)) }
            val scratch = ByteArray(16 * 1024)
            oggFile.inputStream().buffered().use { input ->
                summary = decodeStream(
                    input = input,
                    targetSampleRate = targetSampleRate,
                    cancel = cancel,
                    createPacketDecoder = createPacketDecoder,
                ) { floats ->
                    var offset = 0
                    while (offset < floats.size) {
                        val count = minOf(floats.size - offset, scratch.size / 2)
                        var b = 0
                        for (i in 0 until count) {
                            val s = (floats[offset + i] * 32768f).roundToInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            scratch[b++] = (s and 0xFF).toByte()
                            scratch[b++] = ((s shr 8) and 0xFF).toByte()
                        }
                        dataBytes += b
                        if (dataBytes > maxDataBytes) throw IOException("Decoded WAV exceeds chapter size limit")
                        storageIo { buffered.write(scratch, 0, b) }
                        offset += count
                    }
                }
            }
            storageIo { buffered.flush() }
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            var closeError: IOException? = null
            val currentOut = out
            if (currentOut != null) {
                try {
                    currentOut.close()
                } catch (e: IOException) {
                    closeError = e
                }
            }
            try {
                fos.close()
            } catch (e: IOException) {
                if (closeError == null) {
                    closeError = e
                } else if (closeError !== e) {
                    closeError.addSuppressed(e)
                }
            }
            if (closeError != null) {
                if (primary != null) {
                    primary.addSuppressed(closeError)
                } else {
                    throw ReaderLocalStorageException(closeError)
                }
            }
        }
        if (dataBytes <= 0L) throw IOException("Decoded Ogg Opus WAV is empty")
        val headerWriter = storageIo { openHeaderWriter(wavFile) }
        var headerPrimary: Throwable? = null
        try {
            storageIo {
                headerWriter.seek(0)
                headerWriter.write(wavHeader(targetSampleRate, dataBytes.toInt()))
                headerWriter.sync()
            }
        } catch (t: Throwable) {
            headerPrimary = t
            throw t
        } finally {
            var closeError: IOException? = null
            try {
                headerWriter.close()
            } catch (e: IOException) {
                closeError = e
            }
            if (closeError != null) {
                if (headerPrimary != null) {
                    headerPrimary.addSuppressed(closeError)
                } else {
                    throw ReaderLocalStorageException(closeError)
                }
            }
        }
        return summary
    }

    private fun wavHeader(sampleRate: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes + 36)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
}
