package com.holos.reader.remote

import com.holos.reader.ui.PendingPrivateVoiceUpload
import com.holos.reader.ui.PrivateVoiceMutationOutcome
import com.holos.reader.ui.runPrivateVoiceMutation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class LaneGPrivateVoiceLifecycleTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val token = "test-bearer-token-123456"
    private val key = "5".repeat(32)
    private val enrolledId = "holos-private-" + "4".repeat(32)
    private val enrollment = ReaderVoiceEnrollment(1024, 1, 15, 8_000, 96_000)

    private fun enrollReceipt() =
        mapOf("Content-Type" to "application/json") to """{"id":"$enrolledId","model":"holos-tts"}""".toByteArray()

    private class FakeConn(
        uri: URI,
        private val onExec: (String, String, ByteArray) -> Pair<Int, Pair<Map<String, String>, ByteArray>>,
    ) : HttpsURLConnection(URL(uri.toString())) {
        private val out = ByteArrayOutputStream()
        private var res: Pair<Int, Pair<Map<String, String>, ByteArray>>? = null
        private fun exec() = res ?: onExec(requestMethod ?: "GET", url.path, out.toByteArray()).also { res = it }
        override fun getOutputStream(): OutputStream = out
        override fun getResponseCode(): Int = exec().first
        override fun getContentType(): String? = exec().second.first["Content-Type"]
        override fun getContentLengthLong(): Long = exec().second.second.size.toLong()
        override fun getHeaderField(name: String?): String? =
            exec().second.first.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream(): InputStream = ByteArrayInputStream(exec().second.second)
        override fun getErrorStream(): InputStream? = ByteArrayInputStream(exec().second.second)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    @Test
    fun r347_confirmedMutationStaysSuccessfulWhenCatalogRefreshFails() {
        val sendCalls = AtomicInteger(0)
        val discoverCalls = AtomicInteger(0)
        val voice = ReaderVoice("holos-uk", "r1", "ort-cpu", 24000, true)
        val caps = ReaderCapabilities(2000, voice, offline = null)

        val outcome1 = runPrivateVoiceMutation(
            send = {
                sendCalls.incrementAndGet()
                "Your voice was added."
            },
            discover = {
                discoverCalls.incrementAndGet()
                throw ReaderApiException(ReaderApiProblem.NETWORK)
            },
        )
        assertTrue(outcome1 is PrivateVoiceMutationOutcome.ConfirmedRefreshFailed)
        assertEquals("Your voice was added.", (outcome1 as PrivateVoiceMutationOutcome.ConfirmedRefreshFailed).message)
        assertEquals(1, sendCalls.get())
        assertEquals(1, discoverCalls.get())

        // Follow-up refresh succeeds without re-running send()
        val outcome2 = runPrivateVoiceMutation(
            send = {
                sendCalls.incrementAndGet()
                "Voice deleted."
            },
            discover = {
                discoverCalls.incrementAndGet()
                caps
            },
        )
        assertTrue(outcome2 is PrivateVoiceMutationOutcome.Completed)
        assertEquals("Voice deleted.", (outcome2 as PrivateVoiceMutationOutcome.Completed).message)
    }

    @Test
    fun r377_uploadRetryUsesOriginalKeyAndBytesAfterRecoverableFailure() {
        val originalWav = ByteArray(100) { (it + 1).toByte() }
        val editedWav = ByteArray(100) { (it + 77).toByte() }
        var uriBytes = originalWav
        var uriReads = 0
        val requests = mutableListOf<Pair<String, ByteArray>>()
        val api = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { method, path, bytes ->
                assertEquals("PUT", method)
                requests += path to bytes
                (if (requests.size == 1) 503 else 200) to enrollReceipt()
            }
        }
        val pending = PendingPrivateVoiceUpload(key)
        fun attempt(): String {
            val cancel = ReaderRequestCancellation()
            return pending.withSample(cancel, {
                uriReads++
                uriBytes.copyOf()
            }) { sample ->
                api.enrollVoice(pending.key, sample, enrollment, cancel, { true }) { _, _ -> }
            }
        }

        assertEquals(503, assertThrows(ReaderApiException::class.java) { attempt() }.httpStatus)
        uriBytes = editedWav
        assertEquals(enrolledId, attempt())
        pending.clear()

        assertEquals(1, uriReads)
        assertEquals(listOf("/v1/voice-enrollments/$key", "/v1/voice-enrollments/$key"), requests.map { it.first })
        requests.forEach { (_, bytes) -> assertArrayEquals(originalWav, bytes) }
    }

    @Test
    fun r474_cancelAndClearFinishBeforeBlockedProviderReturnsAndPreventLatePut() {
        for (providerFails in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val cancelled = AtomicBoolean()
            val putConnections = AtomicInteger()
            val lateSample = ByteArray(100) { 7 }
            val cancel = ReaderRequestCancellation(cancelled::get)
            val pending = PendingPrivateVoiceUpload(key)
            val api = ReaderApiV1(origin, token) { uri ->
                putConnections.incrementAndGet()
                FakeConn(uri) { _, _, _ -> 200 to enrollReceipt() }
            }
            val workers = Executors.newFixedThreadPool(2)
            try {
                val attempt = workers.submit<Throwable?> {
                    runCatching {
                        pending.withSample(cancel, {
                            entered.countDown()
                            check(release.await(10, SECONDS))
                            if (providerFails) throw IOException("provider closed")
                            lateSample
                        }) { sample ->
                            api.enrollVoice(pending.key, sample, enrollment, cancel, { true }) { _, _ -> }
                        }
                    }.exceptionOrNull()
                }
                assertTrue(entered.await(5, SECONDS))
                workers.submit {
                    cancelled.set(true)
                    cancel.disconnect()
                    pending.clear()
                }.get(5, SECONDS)
                assertThrows(InterruptedIOException::class.java) { cancel.check() }
                assertFalse(attempt.isDone)

                release.countDown()
                val result = attempt.get(5, SECONDS)
                if (providerFails) assertEquals("provider closed", result?.message)
                else {
                    assertTrue(result is InterruptedIOException)
                    assertArrayEquals(ByteArray(100), lateSample)
                }
                assertEquals(0, putConnections.get())
                assertThrows(InterruptedIOException::class.java) {
                    pending.withSample(ReaderRequestCancellation(), { error("stale retry reopened the URI") }) {
                        error("stale retry recovered the cleared WAV")
                    }
                }
            } finally {
                release.countDown()
                workers.shutdownNow()
            }
        }
    }

    @Test
    fun r474_clearDoesNotWipeAttemptBytesUntilAnActivePutReturns() {
        val putStarted = CountDownLatch(1)
        val finishPut = CountDownLatch(1)
        val original = ByteArray(100) { 7 }
        val sample = original.copyOf()
        val pending = PendingPrivateVoiceUpload(key)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<String> {
                pending.withSample(ReaderRequestCancellation(), { sample }) { sending ->
                    putStarted.countDown()
                    check(finishPut.await(10, SECONDS))
                    assertArrayEquals(original, sending)
                    enrolledId
                }
            }
            assertTrue(putStarted.await(5, SECONDS))
            pending.clear()
            assertArrayEquals(original, sample)
            finishPut.countDown()
            assertEquals(enrolledId, result.get(5, SECONDS))
            assertArrayEquals(ByteArray(100), sample)
        } finally {
            finishPut.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun r382_mapsPrivateVoiceUnavailable422DistinctFromServerAndShortBlock() {
        val privateVoice = ReaderVoice("private-voice-1", "priv-r1", "ort-cpu", 24000, true)
        val caps = ReaderCapabilities(2000, privateVoice, offline = null)

        val api = ReaderApiV1(origin, token) { uri ->
            FakeConn(uri) { _, path, _ ->
                if (path == "/v1/synthesize") {
                    422 to (
                        mapOf("Content-Type" to "application/json") to
                            """{"error":"private_voice_unavailable"}""".toByteArray()
                        )
                } else {
                    404 to (emptyMap<String, String>() to byteArrayOf())
                }
            }
        }

        val err = assertThrows(ReaderApiException::class.java) {
            api.streamBlock(
                capabilities = caps,
                text = "Привіт світе.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                onPcm = {},
            )
        }
        assertEquals(ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE, err.problem)
        assertEquals(422, err.httpStatus)
    }
}
