package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewAudioRequestsTest {
    @Test
    fun previewPausesBookAndCancellationStopsItsTrackWithoutRestartingBook() {
        val events = mutableListOf<String>()
        val previews = PreviewAudioRequests { events += "book paused" }
        val preview = previews.begin { events += "preview cancelled" }
        assertTrue(preview.startAudio({ events += "sample played" }, { events += "track stopped" }))
        previews.cancel(preview)
        previews.finish(preview)
        assertEquals(listOf("book paused", "sample played", "track stopped", "preview cancelled"), events)
    }

    @Test
    fun supersededOrDismissedPreviewCannotStartAudioOrCancelItsReplacement() {
        val previews = PreviewAudioRequests {}
        val first = previews.begin()
        val second = previews.begin()
        assertTrue(first.cancelled.get())
        assertFalse(first.startAudio({ error("stale preview played") }, {}))

        previews.finish(first)
        assertTrue(second.startAudio({}, {}))
        previews.bookPlaybackRequested()
        assertTrue(second.cancelled.get())
        assertTrue(previews.automaticPlaybackAllowed)
    }

    @Test
    fun finishingPreviewReleasesItsTrackAndLeavesBookPaused() {
        var paused = 0
        var stopped = 0
        val previews = PreviewAudioRequests { paused++ }
        val preview = previews.begin()
        preview.startAudio({}, { stopped++ })
        preview.releaseAudio {}
        previews.finish(preview)
        assertFalse(previews.automaticPlaybackAllowed)
        previews.bookPlaybackRequested()
        assertTrue(previews.automaticPlaybackAllowed)
        assertEquals(1, paused)
        assertEquals(0, stopped)
    }
}
