package com.holos.reader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadQueueTest {
    private data class Request(val key: String)
    private val queue = ModelDownloadQueue<Request> { it.key }

    @Test
    fun requestsDeduplicateAndAdvanceExactlyOnceInOrder() {
        val model = Request("model/fp32")
        val fp16 = Request("addon/stress/FP16")
        val int8 = Request("addon/stress/INT8")
        assertEquals(DownloadRequestResult.STARTED, queue.offer(model))
        assertEquals(DownloadRequestResult.QUEUED, queue.offer(fp16))
        assertEquals(DownloadRequestResult.DUPLICATE, queue.offer(model.copy()))
        assertEquals(DownloadRequestResult.DUPLICATE, queue.offer(fp16.copy()))
        assertEquals(DownloadRequestResult.QUEUED, queue.offer(int8))
        assertEquals(listOf(fp16, int8), queue.pending)

        assertSame(fp16, queue.finish(model, canContinue = true))
        assertNull(queue.finish(model, canContinue = true))
        assertSame(fp16, queue.active)
        assertSame(int8, queue.finish(fp16, canContinue = true))
        assertNull(queue.finish(int8, canContinue = true))
        assertNull(queue.active)
    }

    @Test
    fun removingAWaitingRequestLeavesTheActiveTransferAndOrderIntact() {
        val active = Request("active")
        val first = Request("first")
        val middle = Request("middle")
        val last = Request("last")
        listOf(active, first, middle, last).forEach { queue.offer(it) }
        assertFalse(queue.remove(active.key))
        assertTrue(queue.remove(middle.key))
        assertSame(active, queue.active)
        assertEquals(listOf(first, last), queue.pending)
        assertSame(first, queue.finish(active, canContinue = true))
        assertSame(last, queue.finish(first, canContinue = true))
    }

    @Test
    fun aTerminatedServiceDoesNotRestartWaitingTransfers() {
        val active = Request("active")
        queue.offer(active)
        queue.offer(Request("waiting"))
        assertNull(queue.finish(active, canContinue = false))
        assertNull(queue.active)
        assertTrue(queue.pending.isEmpty())
    }

    @Test
    fun addOnRowReflectsAdmissionBeforeTheForegroundServiceStarts() {
        val addon = Request("addon/stress/FP16")
        fun state() = queue.addonDownloadState({ it.key.startsWith("addon/stress/") }) { false }

        assertEquals(AddonDownloadState.AVAILABLE, state())
        assertEquals(DownloadRequestResult.STARTED, queue.offer(addon))
        assertEquals(AddonDownloadState.DOWNLOADING, state())
        assertEquals(DownloadRequestResult.DUPLICATE, queue.offer(addon.copy()))
        queue.finish(addon, canContinue = false)
        assertEquals(AddonDownloadState.AVAILABLE, state())
    }

    @Test
    fun addOnRowTracksQueuedCancelPromotionFailureRetryAndInstallation() {
        val model = Request("model/fp32")
        val fp16 = Request("addon/stress/FP16")
        val int8 = Request("addon/stress/INT8")
        var installed = false
        fun state() = queue.addonDownloadState({ it.key.startsWith("addon/stress/") }) { installed }

        queue.offer(model)
        queue.offer(fp16)
        assertEquals(AddonDownloadState.QUEUED, state())
        assertTrue(queue.remove(fp16.key))
        assertEquals(AddonDownloadState.AVAILABLE, state())

        queue.offer(int8)
        assertSame(int8, queue.finish(model, canContinue = true))
        assertEquals(AddonDownloadState.DOWNLOADING, state())
        assertNull(queue.finish(fp16, canContinue = true))
        assertEquals(AddonDownloadState.DOWNLOADING, state())
        queue.finish(int8, canContinue = true)
        assertEquals(AddonDownloadState.AVAILABLE, state())

        queue.offer(fp16)
        installed = true
        assertEquals(AddonDownloadState.DOWNLOADING, state())
        queue.finish(fp16, canContinue = true)
        assertEquals(AddonDownloadState.INSTALLED, state())
    }
}
