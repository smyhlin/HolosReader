package com.holos.reader.remote

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress

class ReaderPrivateLanTest {
    @Test fun distinguishesAbsentAndUnresolvedAdvertisements() {
        assertEquals(ReaderLanEmptyReason.START_FAILED, readerLanEmptyReason(true, 0, 0))
        assertEquals(ReaderLanEmptyReason.NO_ANNOUNCEMENTS, readerLanEmptyReason(false, 0, 0))
        assertEquals(ReaderLanEmptyReason.UNRESOLVED, readerLanEmptyReason(false, 1, 0))
        assertEquals(ReaderLanEmptyReason.UNRESOLVED, readerLanEmptyReason(false, 3, 2))
        assertEquals(ReaderLanEmptyReason.INCOMPATIBLE, readerLanEmptyReason(false, 1, 1))
    }

    @Test fun AndroidPolicyDenialFailsClosedBeforeAnyHttpBytes() {
        assertTrue(readerLanPolicyDenied(java.net.SocketException().apply { initCause(SecurityException()) }))
        assertFalse(readerLanPolicyDenied(java.net.SocketTimeoutException()))
        assertFalse(readerLanPolicyDenied(java.net.ConnectException()))
        assertTrue(readerOnLink(hasLocalPrefix = true, bestPrefix = 24, allBestRoutesDirect = true))
        assertFalse(readerOnLink(hasLocalPrefix = false, bestPrefix = 24, allBestRoutesDirect = true))
        assertFalse(readerOnLink(hasLocalPrefix = true, bestPrefix = 0, allBestRoutesDirect = true))
        assertFalse(readerOnLink(hasLocalPrefix = true, bestPrefix = null, allBestRoutesDirect = true))
        assertFalse(readerOnLink(hasLocalPrefix = true, bestPrefix = 32, allBestRoutesDirect = false))

        var connections = 0
        val captured = ByteArrayOutputStream()
        val denyingSocket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) { throw SecurityException("fixture") }
            override fun setSoTimeout(timeout: Int) = Unit
            override fun getOutputStream(): java.io.OutputStream = captured
        }
        val origin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val connection = LanReaderHttpConnection(origin.uri.resolve("/v1/synthesize")) { connections++; denyingSocket }
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer fixture")
        connection.setFixedLengthStreamingMode(4)
        connection.outputStream.use { it.write("test".toByteArray()) }
        val denied = assertThrows(ReaderApiException::class.java) { connection.responseCode }
        assertEquals(ReaderApiProblem.LAN_POLICY_DENIED, denied.problem)
        assertEquals(1, connections)
        assertEquals(0, captured.size())
        connection.disconnect()
    }

    @Test fun plaintextOptInRequiresExactLiteralPrivateOrigin() {
        assertEquals("http://192.168.1.42:8443", ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8443").address)
        assertTrue(ReaderOrigin.parsePrivateLanAddress("[fd01::2]:8443").isPrivateLanHttp)
        assertEquals("https://192.168.1.42:8443", ReaderOrigin.parseUserAddress("192.168.1.42:8443").address)
        assertThrows(IllegalArgumentException::class.java) { ReaderOrigin.parse("http://192.168.1.42:8443") }
        assertThrows(IllegalArgumentException::class.java) {
            ReaderApiV1(ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8443"), "test")
        }
        for (bad in listOf("localhost:8443", "example.test:8443", "127.0.0.1:8443", "0.0.0.0",
            "8.8.8.8", "172.32.0.1", "100.64.1.2", "224.0.0.1", "[::1]:8443", "[fe80::1]",
            "[fc01::2]:8443", "[::ffff:c0a8:0101]", "192.168.001.42", "https://192.168.1.42:8443",
            "http://alice@192.168.1.42", "http://192.168.1.42/path", "http://192.168.1.42?a=1",
            "http://192.168.1.42#fragment", "http://192.168.1.42:65536")
        ) assertThrows(bad, IllegalArgumentException::class.java) { ReaderOrigin.parsePrivateLanAddress(bad) }
    }

    @Test fun checksOnLinkPrefixesWithoutCoercingFamilies() {
        fun ip(value: String) = requireNotNull(readerLiteralIp(value))
        assertTrue(sharedReaderPrefix(ip("192.168.31.2"), ip("192.168.20.6"), 20))
        assertFalse(sharedReaderPrefix(ip("192.168.32.2"), ip("192.168.20.6"), 20))
        assertFalse(sharedReaderPrefix(ip("192.168.20.2"), ip("192.168.20.6"), 0))
        assertTrue(sharedReaderPrefix(ip("[fd00:1::1]"), ip("[fd00:1::2]"), 64))
        assertFalse(sharedReaderPrefix(ip("[fd00:1::1]"), ip("[fd00:2::1]"), 64))
        assertFalse(sharedReaderPrefix(ip("[fd00:1::1]"), ip("192.168.20.6"), 24))
    }

    @Test fun discoveryUsesOnlyAdvertisedSchemeAndPortAndRetainsTlsIdentity() {
        fun attrs(scheme: String, identity: String? = null) = buildMap {
            put("api", byteArrayOf('1'.code.toByte()))
            put("scheme", scheme.toByteArray())
            identity?.let { put("host", it.toByteArray()) }
        }
        val ips = listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 2, 3)))
        fun discover(type: String, fields: Map<String, ByteArray>) =
            readerLanCandidates("Reader", type, 7443, fields, ips).map { it.origin.address }
        assertEquals(listOf("https://books.example:7443"), discover(READER_DNS_SD_TYPE, attrs("https", "Books.Example")))
        assertEquals(listOf("https://10.0.2.3:7443"), discover(READER_DNS_SD_TYPE, attrs("https", "10.0.2.3")))
        assertEquals(listOf("https://books.example:7443"), discover("._holosreader._tcp", attrs("https", "books.example")))
        assertEquals(listOf("http://10.0.2.3:7443"), discover("_holosreader._tcp.local.", attrs("http")))
        assertTrue(discover("_holosreader._tcp.example.", attrs("http")).isEmpty())
        assertTrue(discover(READER_DNS_SD_TYPE, attrs("https")).isEmpty())
        assertTrue(discover(READER_DNS_SD_TYPE, attrs("https", "10.0.2.4")).isEmpty())
        assertTrue(discover(READER_DNS_SD_TYPE, attrs("https", "books.example/other")).isEmpty())
        assertTrue(discover("_http._tcp.", attrs("http")).isEmpty())
        assertTrue(discover(READER_DNS_SD_TYPE, attrs("http").minus("api")).isEmpty())
        assertEquals(listOf("http://10.0.2.3:7443"), discover(READER_DNS_SD_TYPE, attrs("http", "example.org")))
    }

    @Test fun clientSendsOnlyToBoundLiteralAndParsesChunkedWithoutFollowingRedirects() {
        val expected = "Reader audio"
        val wire = "HTTP/1.1 200 OK\r\nContent-Type: audio/pcm\r\nTransfer-Encoding: chunked\r\n\r\nc\r\n$expected\r\n0\r\n\r\n"
        val socket = Fixed(wire)
        val origin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val conn = LanReaderHttpConnection(origin.uri.resolve("/v1/synthesize")) { checked ->
            assertEquals("192.168.1.42", checked.hostAddress)
            socket
        }
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer fixture")
        conn.setFixedLengthStreamingMode(4)
        conn.outputStream.use { it.write("test".toByteArray()) }
        assertEquals(200, conn.responseCode)
        assertEquals(expected, conn.inputStream.readBytes().decodeToString())
        assertEquals(InetSocketAddress("192.168.1.42", 8010), socket.peer)
        assertTrue(socket.request.toString(Charsets.US_ASCII.name()).startsWith("POST /v1/synthesize HTTP/1.1\r\nHost: 192.168.1.42:8010\r\n"))
        assertTrue(socket.request.toString(Charsets.US_ASCII.name()).endsWith("Content-Length: 4\r\n\r\ntest"))
        conn.disconnect()
        assertTrue(socket.closedForTest)

        val redirect = Fixed("HTTP/1.1 307 Temporary Redirect\r\nLocation: http://192.168.1.50/\r\nContent-Length: 0\r\n\r\n")
        var sockets = 0
        val redirectConnection = LanReaderHttpConnection(origin.uri.resolve("/v1/capabilities")) { sockets++; redirect }
        assertEquals(307, redirectConnection.responseCode)
        assertEquals(1, sockets)
        assertEquals(InetSocketAddress("192.168.1.42", 8010), redirect.peer)
        redirectConnection.disconnect()
    }

    @Test fun rejectsAmbiguousLengthsAndIncompleteAudio() {
        val uri = ReaderOrigin.parsePrivateLanAddress("10.0.2.2").uri.resolve("/v1/test")
        fun from(headers: String, body: String) = LanReaderHttpConnection(uri) {
            Fixed("HTTP/1.1 200 OK\r\n$headers\r\n\r\n$body")
        }
        listOf(
            "Content-Length: +3",
            "Transfer-Encoding: chunked\r\nContent-Length: 3",
            "Content-Length: 3\r\ncontent-length: 3",
            "Content-Length: 268435502",
            "Transfer-Encoding: gzip",
        ).forEach { headers ->
            assertThrows(ReaderApiException::class.java) { from(headers, "abc").also { c -> try { c.responseCode } finally { c.disconnect() } } }
        }
        val short = from("Content-Length: 3", "ab")
        assertThrows(EOFException::class.java) { short.inputStream.readBytes() }
        short.disconnect()
        val incomplete = from("Transfer-Encoding: chunked", "3\r\nabc\r\n")
        assertThrows(ReaderApiException::class.java) { incomplete.inputStream.readBytes() }
        incomplete.disconnect()
    }

    @Test fun allowsVoiceCatalogRequestHeaderOverPrivateLan() {
        val wire = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}"
        val socket = Fixed(wire)
        val origin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val conn = LanReaderHttpConnection(origin.uri.resolve("/v1/voices")) { socket }
        conn.requestMethod = "GET"
        conn.setRequestProperty("X-Holos-Voice-Catalog", "2")
        assertEquals(200, conn.responseCode)
        assertEquals("{}", conn.inputStream.readBytes().decodeToString())
        val rawReq = socket.request.toString(Charsets.US_ASCII.name())
        assertTrue(rawReq.contains("X-Holos-Voice-Catalog: 2\r\n"))
        conn.disconnect()
    }

    private class Fixed(wire: String) : Socket() {
        val request = ByteArrayOutputStream()
        var peer: SocketAddress? = null
        var closedForTest = false
        private val response = ByteArrayInputStream(wire.toByteArray(Charsets.US_ASCII))
        override fun connect(endpoint: SocketAddress?, timeout: Int) { peer = endpoint }
        override fun setSoTimeout(timeout: Int) {}
        override fun getInputStream() = response
        override fun getOutputStream() = request
        override fun close() { closedForTest = true }
    }
}
