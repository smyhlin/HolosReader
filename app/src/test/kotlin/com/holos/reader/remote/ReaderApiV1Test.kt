package com.holos.reader.remote

import java.io.ByteArrayInputStream
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderApiV1Test {
    private val origin = ReaderOrigin.parse("https://Reader.example.test:443/")
    private val live = """{"voice":"holos-uk","recipe":"holos-fp32-speaker84-r1","backend":"cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le"}"""

    @Test
    fun onlyRootHttpsOriginsAreAcceptedAndDefaultPortIsCanonical() {
        assertEquals("https://reader.example.test", origin.address)
        assertEquals("https://reader.example.test:9443", ReaderOrigin.parse("https://reader.example.test:9443").address)
        assertEquals("https://[::1]:9443", ReaderOrigin.parse("https://[::1]:9443/").address)
        for (invalid in listOf(
            "http://reader.example.test", "https://token@reader.example.test", "https://reader.example.test/v1",
            "https://reader.example.test/?token=secret", "https://reader.example.test/#secret",
            "https://reader.example.test:0", "//reader.example.test",
        )) {
            assertThrows(IllegalArgumentException::class.java) { ReaderOrigin.parse(invalid) }
        }
    }

    @Test
    fun discoverySendsExactlyOneTextFreeGetToConfiguredOrigin() {
        val fixture = Reply(200, capabilities())
        val result = ReaderApiV1(origin, "fixture-token") { uri ->
            assertEquals(URI("https://reader.example.test/v1/capabilities"), uri)
            fixture
        }.discover()
        assertEquals("GET", fixture.requestMethod)
        assertFalse(fixture.doOutput)
        assertFalse(fixture.instanceFollowRedirects)
        assertEquals("Bearer fixture-token", fixture.getRequestProperty("Authorization"))
        assertEquals("application/json", fixture.getRequestProperty("Accept"))
        assertEquals("holos-uk", result.live.voice)
        assertEquals(24_000, result.live.sampleRate)
        assertNull(result.offline)
        assertTrue(fixture.closed)
    }

    @Test
    fun rejectsCrossOriginAndSameOriginRedirectsWithoutSendingAnotherRequest() {
        for (destination in listOf("https://other.test", "https://reader.example.test/another", "http://reader.example.test")) {
            var attempts = 0
            val reply = Reply(307, "", location = destination)
            val error = assertThrows(ReaderApiException::class.java) {
                ReaderApiV1(origin, "fixture-token") {
                    attempts++
                    reply
                }.discover()
            }
            assertEquals(ReaderApiProblem.REDIRECT, error.problem)
            assertEquals(1, attempts)
            assertTrue(reply.closed)
        }
    }

    @Test
    fun distinguishesTrustAuthenticationAndProtocolFailures() {
        val invalidCert = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { throw SSLHandshakeException("fixture") }.discover()
        }
        assertEquals(ReaderApiProblem.TLS, invalidCert.problem)
        val auth = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(origin, null) { Reply(401, "") }.discover()
        }
        assertEquals(ReaderApiProblem.AUTHENTICATION, auth.problem)
        for (response in listOf(
            Reply(404, ""), Reply(200, capabilities(version = 2)),
            Reply(200, capabilities(), mime = "text/html"), Reply(200, " ".repeat(65_537)),
            Reply(200, capabilities().replace("pcm_s16le", "float")),
            Reply(200, capabilities().replace("\"apiVersion\":1", "\"apiVersion\":1,\"apiVersion\":1")),
        )) {
            val wrong = assertThrows(ReaderApiException::class.java) { ReaderApiV1(origin, null) { response }.discover() }
            assertEquals(ReaderApiProblem.INCOMPATIBLE, wrong.problem)
            assertTrue(response.closed)
        }
        assertThrows(IllegalArgumentException::class.java) { ReaderApiV1(origin, "token\r\ninjected") }
    }

    @Test
    fun offlineCapabilitiesRetainSeparateRecipeAndExactLimits() {
        val offline = live.dropLast(1).replace("holos-fp32-speaker84-r1", "offline-recipe") +
            ""","cacheVersion":2,"pauseMs":260,"maxRequestBytes":2097152,"maxChapters":256,"maxBlocksPerChapter":1024,"maxSegmentsPerBlock":16}"""
        val result = ReaderApiV1(origin, "fixture-token") { Reply(200, capabilities(offline = offline)) }.discover()
        assertEquals("offline-recipe", result.offline?.voice?.recipe)
        assertEquals(16, result.offline?.maxSegmentsPerBlock)
        assertEquals(2, result.offline?.cacheVersion)
        assertEquals(260, result.offline?.pauseMs)
    }

    private fun capabilities(version: Int = 1, offline: String = "null") =
        """{"apiVersion":$version,"maxTextCodePoints":2000,"live":$live,"offline":$offline}"""

    private class Reply(
        private val status: Int,
        private val body: String,
        private val mime: String = "application/json; charset=utf-8",
        private val location: String? = null,
    ) : HttpsURLConnection(URI("https://reader.example.test").toURL()) {
        var closed = false
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun getHeaderField(name: String) = when (name) {
            "Content-Type" -> mime
            "Location" -> location
            else -> null
        }
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
