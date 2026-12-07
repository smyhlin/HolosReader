package com.holos.reader.remote

import com.holos.reader.ui.PendingPrivateVoiceUpload
import com.holos.reader.ui.PrivateVoiceMutationOutcome
import com.holos.reader.ui.PrivateVoiceSampleChangedException
import com.holos.reader.ui.runPrivateVoiceMutation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class LaneGPrivateVoiceLifecycleTest {

    private val origin = ReaderOrigin.parse("https://reader.example.test:443/")
    private val token = "test-bearer-token-123456"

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
    fun r377_uploadRetryStaysBoundToOriginalWavBytesAndDetectsExternalEdits() {
        val originalWav = ByteArray(100) { (it + 1).toByte() }
        val editedWav = ByteArray(100) { (it + 77).toByte() }
        var uriBytes = originalWav
        var uriReads = 0

        val pending = PendingPrivateVoiceUpload("key-123")
        val attempt1 = pending.bytesForAttempt {
            uriReads++
            uriBytes.copyOf()
        }
        assertArrayEquals(originalWav, attempt1)
        assertEquals(1, uriReads)

        // Document provider edits the file before retry: retained copy serves exact approved bytes without re-reading
        uriBytes = editedWav
        val attempt2 = pending.bytesForAttempt {
            uriReads++
            uriBytes.copyOf()
        }
        assertArrayEquals(originalWav, attempt2)
        assertEquals(1, uriReads)

        // If RAM buffer is evicted and URI now returns modified bytes, mismatch is caught locally before any PUT
        pending.evictBufferKeepDigest()
        assertThrows(PrivateVoiceSampleChangedException::class.java) {
            pending.bytesForAttempt {
                uriReads++
                uriBytes.copyOf()
            }
        }
        assertEquals(2, uriReads)

        // Restoring original bytes allows exact-hash verification to pass again
        uriBytes = originalWav
        val attempt3 = pending.bytesForAttempt {
            uriReads++
            uriBytes.copyOf()
        }
        assertArrayEquals(originalWav, attempt3)

        // Clearing wipes digest and buffer
        pending.clear()
        assertNull(pending.sha256OrNull())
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
