package com.holos.reader.remote

import com.holos.reader.epub.PortableLibraryBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderOpusContractTest {
    @Test
    fun migratesLegacyPoliciesAndDefaultsMissingOrUnknownToAutomatic() {
        assertEquals(LiveTransportPolicy.AUTOMATIC to true, LiveTransportPolicy.fromPersisted("PREFER_OPUS_FALLBACK_PCM"))
        assertEquals(LiveTransportPolicy.DATA_SAVER to true, LiveTransportPolicy.fromPersisted("FORCE_OPUS_DATA_SAVER"))
        assertEquals(LiveTransportPolicy.HIGH_QUALITY to true, LiveTransportPolicy.fromPersisted("PCM_ONLY"))

        assertEquals(LiveTransportPolicy.AUTOMATIC to false, LiveTransportPolicy.fromPersisted("AUTOMATIC"))
        assertEquals(LiveTransportPolicy.DATA_SAVER to false, LiveTransportPolicy.fromPersisted("DATA_SAVER"))
        assertEquals(LiveTransportPolicy.HIGH_QUALITY to false, LiveTransportPolicy.fromPersisted("HIGH_QUALITY"))

        assertEquals(LiveTransportPolicy.AUTOMATIC to false, LiveTransportPolicy.fromPersisted(null))
        assertEquals(LiveTransportPolicy.AUTOMATIC to false, LiveTransportPolicy.fromPersisted(""))
        assertEquals(LiveTransportPolicy.AUTOMATIC to false, LiveTransportPolicy.fromPersisted("UNKNOWN_FUTURE_MODE"))
    }

    @Test
    fun enforcesThreeModeNegotiationMatrixAcrossNetworkCostsAndConsent() {
        // Automatic: economical Opus on metered/unknown; higher-quality PCM16 on unmetered Wi-Fi.
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = false),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.AUTOMATIC, true, true, NetworkCost.UNMETERED_WIFI),
        )
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.AUTOMATIC, true, true, NetworkCost.METERED),
        )
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.AUTOMATIC, true, true, NetworkCost.UNKNOWN),
        )
        // Automatic on PCM-only server discloses fallback on metered/unknown.
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.AUTOMATIC, false, true, NetworkCost.METERED),
        )
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.AUTOMATIC, false, true, NetworkCost.UNKNOWN),
        )

        // Forced Data saver: requests economical Opus even on unmetered Wi-Fi.
        for (cost in NetworkCost.entries) {
            assertEquals(
                LiveFormatDecision.Selected(LiveAudioFormat.OGG_OPUS, fellBackToPcm = false),
                ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.DATA_SAVER, true, true, cost),
            )
        }
        // Forced Data saver on PCM-only: unmetered falls back with disclosure; metered/unknown requires explicit consent.
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true),
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.DATA_SAVER, false, true, NetworkCost.UNMETERED_WIFI),
        )
        assertTrue(
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.DATA_SAVER, false, true, NetworkCost.METERED)
                is LiveFormatDecision.Blocked,
        )
        assertTrue(
            ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.DATA_SAVER, false, true, NetworkCost.UNKNOWN)
                is LiveFormatDecision.Blocked,
        )
        assertEquals(
            LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = true, userApprovedMeteredFallback = true),
            ReaderOpusNegotiator.chooseLiveFormat(
                LiveTransportPolicy.DATA_SAVER, false, true, NetworkCost.METERED, allowMeteredPcmFallback = true,
            ),
        )

        // High quality: requests lossless PCM16 across all network costs even when Opus is offered.
        for (cost in NetworkCost.entries) {
            assertEquals(
                LiveFormatDecision.Selected(LiveAudioFormat.PCM_S16LE, fellBackToPcm = false),
                ReaderOpusNegotiator.chooseLiveFormat(LiveTransportPolicy.HIGH_QUALITY, true, true, cost),
            )
        }
    }

    @Test
    fun formatsEffectiveTransportLabelsAndKeepsPortableBackupIndependent() {
        val opus = EffectiveLiveTransport(
            LiveAudioFormat.OGG_OPUS, 24000, 32000, LiveTransportPolicy.DATA_SAVER, NetworkCost.METERED, fellBackToPcm = false,
        )
        assertEquals("Ogg Opus · 32 kbps · 24 kHz", opus.shortLabel(en = true))

        val pcmHq = EffectiveLiveTransport(
            LiveAudioFormat.PCM_S16LE, 48000, null, LiveTransportPolicy.HIGH_QUALITY, NetworkCost.UNMETERED_WIFI, fellBackToPcm = false,
        )
        assertEquals("PCM16 · 48 kHz", pcmHq.shortLabel(en = true))

        val pcmFallback = EffectiveLiveTransport(
            LiveAudioFormat.PCM_S16LE, 24000, null, LiveTransportPolicy.AUTOMATIC, NetworkCost.METERED, fellBackToPcm = true,
        )
        assertEquals("PCM16 · 24 kHz (fallback)", pcmFallback.shortLabel(en = true))

        val pcmApproved = EffectiveLiveTransport(
            LiveAudioFormat.PCM_S16LE, 24000, null, LiveTransportPolicy.DATA_SAVER, NetworkCost.METERED,
            fellBackToPcm = true, userApprovedMeteredFallback = true,
        )
        assertEquals("PCM16 · 24 kHz (metered fallback)", pcmApproved.shortLabel(en = true))

        // Server streaming quality lives in reader_server prefs and must not leak into PortableLibraryBackup.
        assertFalse("live_transport_policy" in PortableLibraryBackup.SAFE_PREFERENCE_KEYS)
        val filtered = PortableLibraryBackup.filterSafePreferences(
            mapOf("live_transport_policy" to "DATA_SAVER", "speed" to 1.25f),
        )
        assertEquals(mapOf("speed" to 1.25f), filtered)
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
