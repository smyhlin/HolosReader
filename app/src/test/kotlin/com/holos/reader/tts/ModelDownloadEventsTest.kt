package com.holos.reader.tts

import com.holos.reader.tts.ModelDownloadService.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadEventsTest {
    private val running = Status("Model", "Downloading", 50, running = true, isModel = true)
    private val complete = running.copy(message = "Complete", percent = null, running = false)

    @Test
    fun successRefreshesObserversAndIsPresentedByOnlyOne() {
        val events = ModelDownloadEvents()
        val refreshes = mutableListOf<String>()
        val confirmations = mutableListOf<String>()
        val firstStatus: (Status?) -> Unit = { _ -> }
        val secondStatus: (Status?) -> Unit = { _ -> }
        events.observe(firstStatus, { refreshes += "first" }, { confirmations += "first"; true })
        events.observe(secondStatus, { refreshes += "second" }, { confirmations += "second"; true })

        events.publish(running)
        assertTrue(events.finish(complete))
        assertNull(events.status)
        assertEquals(1L, events.installedRevision)
        assertEquals(listOf("first", "second"), refreshes)
        assertEquals(listOf("first"), confirmations)
    }

    @Test
    fun backgroundSuccessDoesNotReplayAndFailureRemainsVisible() {
        val events = ModelDownloadEvents()
        assertFalse(events.finish(complete))
        var visible: Status? = running
        events.observe({ visible = it }, { error("replayed installation") }, { error("replayed success") })
        assertNull(visible)

        val failed = complete.copy(failed = true)
        assertFalse(events.finish(failed))
        assertEquals(failed, visible)
        assertEquals(1L, events.installedRevision)
    }

    @Test
    fun completionDoesNotClearLaterProgressPublishedDuringRefresh() {
        val events = ModelDownloadEvents()
        val next = running.copy(title = "Next model", percent = 0)
        events.observe({}, { events.publish(next) }, { true })

        assertTrue(events.finish(complete))
        assertEquals(next, events.status)
    }
    @Test
    fun cancelledTransferDoesNotAnnounceSuccessOrAdvanceInstalledRevision() {
        val events = ModelDownloadEvents()
        val cancelled = complete.copy(message = "Cancelled", cancelled = true)
        var visible: Status? = null
        events.observe({ visible = it }, { error("Cancellation is not an installation") }, { error("Cancellation is not success") })
        events.publish(running.copy(cancelling = true))
        assertFalse(events.finish(cancelled))
        assertEquals(cancelled, visible)
        assertEquals(0L, events.installedRevision)
    }

}
