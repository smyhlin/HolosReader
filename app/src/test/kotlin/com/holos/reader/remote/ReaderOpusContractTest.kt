package com.holos.reader.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderOpusContractTest {
    @Test
    fun enforcesDataSaverNoSilentPcmFallbackOnMeteredNetwork() {
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.FORCE_OPUS_DATA_SAVER, true, true, true),
        )
        val blocked = ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.FORCE_OPUS_DATA_SAVER, false, true, true)
        assertTrue(blocked is LiveFormatDecision.Blocked)
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.PREFER_OPUS_FALLBACK_PCM, false, true, true),
        )
    }

    @Test
    fun parsesRfc7845OpusHeadAndComputesPresentationFrames() {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1; head[9] = 1
        head[10] = (312 and 0xFF).toByte(); head[11] = ((312 ushr 8) and 0xFF).toByte()
        head[12] = (24000 and 0xFF).toByte(); head[13] = ((24000 ushr 8) and 0xFF).toByte()
        val info = OggOpusHeaderParser.parseOpusHead(head)!!
        assertEquals(1, info.channels)
        assertEquals(312, info.preSkip48k)
        assertEquals(24000, info.inputSampleRate)
        assertEquals(48000L, OggOpusHeaderParser.presentationFrames48k(48312L, info.preSkip48k))
    }

    @Test
    fun demuxesOggPagesAndPreservesEosGranulePos() {
        fun oggPage(headerType: Int, granule: Long, payload: ByteArray): ByteArray {
            val out = ByteArray(27 + 1 + payload.size)
            "OggS".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
            out[4] = 0
            out[5] = headerType.toByte()
            for (i in 0 until 8) out[6 + i] = ((granule ushr (8 * i)) and 0xFFL).toByte()
            out[26] = 1
            out[27] = payload.size.toByte()
            payload.copyInto(out, 28)
            return out
        }
        val stream = oggPage(0x02, 0L, "OpusHead".toByteArray()) +
            oggPage(0x00, 0L, "OpusTags".toByteArray()) +
            oggPage(0x04, 1270L, byteArrayOf(1, 2, 3, 4))
        val events = mutableListOf<OggPacketEvent>()
        val bytes = OggPageStreamDemuxer.demux(stream.inputStream(), ReaderRequestCancellation()) { events.add(it) }
        assertEquals(stream.size.toLong(), bytes)
        assertEquals(3, events.size)
        assertEquals("OpusHead", String(events[0].payload, Charsets.US_ASCII))
        assertEquals("OpusTags", String(events[1].payload, Charsets.US_ASCII))
        assertEquals(1270L, events[2].pageGranulePos)
        assertTrue(events[2].isEosPage)
    }
}
