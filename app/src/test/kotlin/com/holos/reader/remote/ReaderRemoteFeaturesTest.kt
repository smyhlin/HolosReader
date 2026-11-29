package com.holos.reader.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderRemoteFeaturesTest {
    @Test fun blocksOnlyAnUnresolvedAdaptiveChoiceOnAnActiveServer() {
        assertFalse(blocksRemotePlaybackForAdaptive(false, true, false))
        assertFalse(blocksRemotePlaybackForAdaptive(true, false, false))
        assertTrue(blocksRemotePlaybackForAdaptive(true, true, false))
        assertFalse(blocksRemotePlaybackForAdaptive(true, true, true))
    }
}
