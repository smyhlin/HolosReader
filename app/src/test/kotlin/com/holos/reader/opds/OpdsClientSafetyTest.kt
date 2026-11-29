package com.holos.reader.opds

import java.io.InterruptedIOException
import java.net.URI
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsClientSafetyTest {
    private val source = URI("https://catalog.test/opds")

    @Test
    fun explicitCancellationClosesBlockedRequestAndNoLaterWorkRuns() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val response = object : Response(source) {
            override fun getResponseCode(): Int {
                entered.countDown()
                check(released.await(3, TimeUnit.SECONDS))
                return 200
            }
            override fun disconnect() {
                super.disconnect()
                released.countDown()
            }
        }
        val request = OpdsRequest()
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try { OpdsClient(source) { response }.feed(source, request) }
            catch (error: Throwable) { failure.set(error) }
        }
        thread.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            request.cancel()
            thread.join(2000)
            assertFalse(thread.isAlive)
            assertTrue(response.disconnected)
            assertTrue(failure.get() is InterruptedIOException)
        } finally {
            request.cancel()
            thread.interrupt()
            thread.join(2000)
        }
        var connects = 0
        assertThrows(InterruptedIOException::class.java) {
            OpdsClient(source) { connects++; Response(it) }.feed(source, request)
        }
        assertEquals(0, connects)
    }

    @Test(timeout = 6000)
    fun cancellationReturnsWhileSlowSocketTeardownRunsOffTheCallingThread() {
        val requestEntered = CountDownLatch(1)
        val disconnectEntered = CountDownLatch(1)
        val allowDisconnect = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val cancelReturned = CountDownLatch(1)
        val requestFinished = CountDownLatch(1)
        val request = OpdsRequest()
        val failure = AtomicReference<Throwable?>()
        val response = object : Response(source) {
            override fun getResponseCode(): Int {
                requestEntered.countDown()
                check(disconnected.await(4, TimeUnit.SECONDS))
                return 200
            }
            override fun disconnect() {
                disconnectEntered.countDown()
                check(allowDisconnect.await(4, TimeUnit.SECONDS))
                super.disconnect()
                disconnected.countDown()
            }
        }
        val worker = Thread {
            try { OpdsClient(source) { response }.feed(source, request) }
            catch (error: Throwable) { failure.set(error) }
            finally { requestFinished.countDown() }
        }
        val caller = Thread { request.cancel(); cancelReturned.countDown() }
        worker.start()
        try {
            assertTrue(requestEntered.await(1, TimeUnit.SECONDS))
            caller.start()
            assertTrue("Cancel must return without waiting for socket teardown", cancelReturned.await(1, TimeUnit.SECONDS))
            assertTrue(disconnectEntered.await(1, TimeUnit.SECONDS))
            assertEquals("The deliberately blocked socket is not yet closed", 1L, disconnected.count)
            allowDisconnect.countDown()
            assertTrue("The socket must actually close", disconnected.await(1, TimeUnit.SECONDS))
            assertTrue(requestFinished.await(1, TimeUnit.SECONDS))
            assertTrue(failure.get() is InterruptedIOException)
        } finally {
            allowDisconnect.countDown()
            request.cancel()
            worker.interrupt()
            worker.join(1000)
            caller.join(1000)
        }
    }

    @Test
    fun negotiatesBothCatalogFormatsAndKeepsCredentialsOffDifferentPorts() {
        val first = Response(source, 302, "https://catalog.test:8443/catalog")
        val target = URI("https://catalog.test:8443/catalog")
        val second = Response(target, body = """{"metadata":{"title":"JSON"},"publications":[]}""".toByteArray())
        val responses = ArrayDeque(listOf(first, second))
        val client = OpdsClient(source, "reader", "secret") { responses.removeFirst() }
        assertEquals("JSON", client.feed(source).title)
        assertTrue(first.getRequestProperty("Accept").contains("application/opds+json"))
        assertTrue(first.getRequestProperty("Accept").contains("application/atom+xml"))
        assertTrue(first.getRequestProperty("Authorization").startsWith("Basic "))
        assertNull(second.getRequestProperty("Authorization"))
    }

    @Test
    fun failedStatusesStayTypedAndCompletedConnectionsAreDetached() {
        val forbidden = Response(source, 401)
        val error = assertThrows(OpdsHttpException::class.java) { OpdsClient(source) { forbidden }.feed(source) }
        assertEquals(401, error.status)
        assertTrue(forbidden.disconnected)

        val response = Response(source)
        val request = OpdsRequest()
        OpdsClient(source) { response }.feed(source, request)
        assertEquals(1, response.disconnects)
        request.cancel()
        assertEquals(1, response.disconnects)
    }

    @Test
    fun boundsUnknownLengthStreamsAndDoesNotDoubleCountChunkedInput() {
        val accepted = Response(source, body = (
            "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>" +
                "x".repeat(1100 * 1024) + "</title></feed>"
            ).toByteArray())
        assertEquals(1100 * 1024, OpdsClient(source) { accepted }.feed(source).title.length)
        val rejected = Response(source, body = ByteArray(2 * 1024 * 1024 + 1) { ' '.code.toByte() })
        assertThrows(OpdsLimitException::class.java) { OpdsClient(source) { rejected }.feed(source) }
        assertTrue(rejected.disconnected)
    }

    @Test
    fun jsonSearchUsesTheSameCancellableRequestForResultFetch() {
        val expected = URI("https://catalog.test/find?query=book%20%26%20name")
        val client = OpdsClient(source) { uri ->
            assertEquals(expected, uri)
            Response(uri, body = """{"metadata":{"title":"Results"},"publications":[]}""".toByteArray())
        }
        assertEquals("Results", client.search(OpdsSearch.UriTemplate(source, "/find{?query}"), "book & name").title)
    }

    private open class Response(
        uri: URI,
        private val code: Int = 200,
        private val redirect: String? = null,
        private val body: ByteArray = "<feed xmlns=\"http://www.w3.org/2005/Atom\"/>".toByteArray(),
    ) : HttpsURLConnection(uri.toURL()) {
        var disconnects = 0
        val disconnected get() = disconnects > 0
        override fun getResponseCode() = code
        override fun getHeaderField(name: String): String? = redirect.takeIf { name == "Location" }
        override fun getInputStream() = body.inputStream()
        override fun disconnect() { disconnects++ }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
