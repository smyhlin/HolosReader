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
}
