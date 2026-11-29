package com.holos.reader.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadTargetLocksTest {
    @Test
    fun waitingWriterKeepsTheSameMonitorWhenTheFirstOwnerLeaves() {
        val locks = DownloadTargetLocks()
        val firstInside = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondInside = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val thirdInside = CountDownLatch(1)
        val otherInside = CountDownLatch(1)
        val first = Thread {
            locks.withLock("model") { firstInside.countDown(); releaseFirst.await() }
        }
        val second = Thread {
            locks.withLock("model") { secondInside.countDown(); releaseSecond.await() }
        }
        val third = Thread { locks.withLock("model") { thirdInside.countDown() } }
        val other = Thread { locks.withLock("other model") { otherInside.countDown() } }
        try {
            first.start()
            assertTrue(firstInside.await(2, TimeUnit.SECONDS))
            second.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (second.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
            assertTrue("Second writer must already be waiting on the retained monitor", second.state == Thread.State.BLOCKED)
            releaseFirst.countDown()
            assertTrue(secondInside.await(2, TimeUnit.SECONDS))
            first.join(2_000)
            third.start()
            other.start()
            assertTrue("Other targets remain independent", otherInside.await(2, TimeUnit.SECONDS))
            assertFalse("Third writer must not bypass the waiting owner", thirdInside.await(100, TimeUnit.MILLISECONDS))
            releaseSecond.countDown()
            assertTrue(thirdInside.await(2, TimeUnit.SECONDS))
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            listOf(first, second, third, other).forEach { it.join(2_000) }
        }
    }
}
