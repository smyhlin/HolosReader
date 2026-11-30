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
}
