package com.holos.reader.ui

import com.holos.reader.glossary.XRayScope
import com.holos.reader.opds.OpdsClient
import com.holos.reader.opds.OpdsFeed
import com.holos.reader.opds.OpdsRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class XRayCoverageAndOpdsSessionTest {

    @Test
    fun r338_coverageReportScopesUnavailableChaptersWithoutLeakingFuture() {
        // Chapter 0 unavailable, chapter 1 loaded (empty), chapter 2 current, chapter 4 future unavailable
        val report = XRayCoverageReport(unavailableSpines = setOf(0, 4))

        // In BOOK_SO_FAR at spine 2: only spine 0 is reported; future spine 4 is NEVER leaked!
        assertEquals(setOf(0), report.unavailableInScope(XRayScope.BOOK_SO_FAR, currentSpine = 2))

        // In IN_THIS_CHAPTER at spine 2: unrelated earlier failure at spine 0 does NOT mark current chapter incomplete!
        assertTrue(report.unavailableInScope(XRayScope.IN_THIS_CHAPTER, currentSpine = 2).isEmpty())

        // In IN_THIS_CHAPTER at spine 0: current chapter itself is unavailable
        assertEquals(setOf(0), report.unavailableInScope(XRayScope.IN_THIS_CHAPTER, currentSpine = 0))

        // Complete coverage (including genuinely empty Loaded(emptyList()) chapters) has empty unavailable set
        val complete = XRayCoverageReport(emptySet())
        assertTrue(complete.unavailableInScope(XRayScope.BOOK_SO_FAR, currentSpine = 2).isEmpty())
        assertTrue(complete.unavailableInScope(XRayScope.IN_THIS_CHAPTER, currentSpine = 2).isEmpty())
    }

    @Test
    fun r375_opdsRetainedSessionPreservesStateAcrossRecreationAndCancelsOnClose() {
        val session = OpdsRetainedSession()
        assertFalse(session.isRestorable())

        val client = OpdsClient(URI("https://opds.example.test"))
        val feed = OpdsFeed(
            title = "Catalog Page 2",
            entries = emptyList(),
            search = null,
            next = null,
            previous = null,
            start = null,
            subsections = emptyList(),
            facets = emptyList(),
        )
        val page = OpdsRetainedPage(
            url = URI("https://opds.example.test/page/2"),
            feed = feed,
            reload = { _, _ -> feed },
            filter = "fantasy",
            index = 7,
            offset = -24,
        )
        session.activeClient = client
        session.currentUsername = "reader-user"
        session.history.addLast(page)
        val inflightReq = OpdsRequest()
        session.downloadRequests["acq-key-1"] = inflightReq

        assertTrue(session.isRestorable())
        assertEquals("fantasy", session.history.last().filter)
        assertEquals(7, session.history.last().index)
        assertEquals(-24, session.history.last().offset)
        inflightReq.check(Long.MAX_VALUE) // not cancelled yet

        // Explicit close cancels in-flight downloads, increments generation, and clears history/credentials
        val genBefore = session.generation.get()
        session.cancelAndClear()
        assertFalse(session.isRestorable())
        assertTrue(runCatching { inflightReq.check(Long.MAX_VALUE) }.isFailure)
        assertTrue(session.history.isEmpty())
        assertTrue(session.downloadRequests.isEmpty())
        assertNull(session.activeClient)
        assertEquals("", session.currentUsername)
        assertTrue(session.generation.get() > genBefore)
    }

    @Test
    fun r427_resolveExpiredOpdsStartUrlEnforcesSameOriginAndPrefersFeedStart() {
        val origin = URI("https://opds.example.test:8443")
        val sameOriginStart = URI("https://opds.example.test:8443/opds")
        val crossOriginStart = URI("https://evil.example.test:8443/opds")

        assertEquals(sameOriginStart, resolveExpiredOpdsStartUrl(origin, sameOriginStart, "https://opds.example.test:8443/root"))
        // Cross-origin feed.start is rejected, falling back to verified same-origin saved catalog URL
        assertEquals(
            URI("https://opds.example.test:8443/root"),
            resolveExpiredOpdsStartUrl(origin, crossOriginStart, "https://opds.example.test:8443/root"),
        )
        // Cross-origin everywhere returns null
        assertNull(resolveExpiredOpdsStartUrl(origin, crossOriginStart, "https://other.example.test/opds"))
    }

    @Test
    fun expiredPageRecoveryNeverReplaysAnExpiredOrRevisionPinnedStart() {
        val origin = URI("https://opds.example.test:8443/opds")
        val expired = URI("$origin?page=2&rev=0123456789abcdef")
        val pinned = URI("$origin?page=1&rev=0123456789abcdef")
        val crossOrigin = URI("https://other.example.test:8443/opds")

        assertEquals(origin, resolveExpiredOpdsStartUrl(origin, expired, origin.toString(), expired))
        assertEquals(origin, resolveExpiredOpdsStartUrl(origin, pinned, origin.toString(), expired))
        assertNull(resolveExpiredOpdsStartUrl(origin, pinned, crossOrigin.toString(), expired))
        assertNull(resolveExpiredOpdsStartUrl(origin, origin, origin.toString(), origin))
    }

    @Test
    fun r428_retainedSessionBuffersDownloadOutcomesAcrossDetachReattachAndBlocksSupersededSession() {
        val session = OpdsRetainedSession()
        val client = OpdsClient(URI("https://opds.example.test"))
        val entry = com.holos.reader.opds.OpdsEntry(
            id = "urn:book:1",
            title = "Test Book",
            authors = emptyList(),
            summary = null,
            updated = null,
            epub = URI("https://opds.example.test/book1.epub"),
            epubLength = null,
            acquisitionTitle = null,
            cover = null,
            catalog = null,
        )
        val gen = session.generation.get()

        // Detach (no listener attached): outcome is buffered during rotation window
        session.detachDownloadOutcomeListener()
        val errOutcome = OpdsDownloadOutcome("acq-1", client, entry, null, Result.failure(java.io.IOException("net")))
        session.deliverDownloadOutcome(gen, errOutcome)

        // New dialog attaches after recreation: buffered outcome is delivered and drained once
        val delivered = mutableListOf<OpdsDownloadOutcome>()
        session.attachDownloadOutcomeListener {
            delivered.addAll(session.drainPendingOutcomes(gen))
        }
        assertEquals(1, delivered.size)
        assertEquals("acq-1", delivered.single().acquisition)

        // Explicit close increments generation; stale outcome from superseded generation is ignored
        session.cancelAndClear()
        session.deliverDownloadOutcome(gen, errOutcome)
        assertEquals(1, delivered.size)
    }

    @Test
    fun r449_delayedUiCallbackAfterPreDetachDeliveryPreservesOutcomeForRestoredDialog() {
        val session = OpdsRetainedSession()
        val client = OpdsClient(URI("https://opds.example.test"))
        val entry = com.holos.reader.opds.OpdsEntry(
            id = "urn:book:449",
            title = "Rotation Race Book",
            authors = emptyList(),
            summary = null,
            updated = null,
            epub = URI("https://opds.example.test/book449.epub"),
            epubLength = null,
            acquisitionTitle = null,
            cover = null,
            catalog = null,
        )
        val gen = session.generation.get()

        // Old dialog is still attached; its listener posts a delayed UI runnable
        var oldDialogAvailable = true
        val oldDialogDelivered = mutableListOf<OpdsDownloadOutcome>()
        val pendingUiRunnables = mutableListOf<() -> Unit>()
        session.attachDownloadOutcomeListener {
            pendingUiRunnables.add {
                if (!oldDialogAvailable) return@add
                oldDialogDelivered.addAll(session.drainPendingOutcomes(gen))
            }
        }

        // Worker finishes while old dialog is still attached -> queues UI runnable
        val errOutcome = OpdsDownloadOutcome("acq-449", client, entry, null, Result.failure(java.io.IOException("401/net")))
        session.deliverDownloadOutcome(gen, errOutcome)
        assertEquals(1, pendingUiRunnables.size)

        // Device rotates BEFORE the old dialog's UI runnable executes
        oldDialogAvailable = false
        session.detachDownloadOutcomeListener()

        // Old runnable finally runs on UI thread, sees closed dialog, and must NOT drain/drop the outcome
        pendingUiRunnables.forEach { it() }
        assertTrue(oldDialogDelivered.isEmpty())

        // Restored dialog attaches and drains the preserved outcome exactly once
        val restoredDelivered = mutableListOf<OpdsDownloadOutcome>()
        session.attachDownloadOutcomeListener {
            restoredDelivered.addAll(session.drainPendingOutcomes(gen))
        }
        assertEquals(1, restoredDelivered.size)
        assertEquals("acq-449", restoredDelivered.single().acquisition)
        assertTrue(session.drainPendingOutcomes(gen).isEmpty())
    }
}
