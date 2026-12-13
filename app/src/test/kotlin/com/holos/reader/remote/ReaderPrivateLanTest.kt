package com.holos.reader.remote

import com.holos.reader.tts.TtsDiagnostics
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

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

    @Test fun syncPullSerializesValidatedSinceAndLimitOnLanAndRejectsInvalidQueries() {
        val origin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val requestLines = mutableListOf<String>()

        fun syncEventJson(seq: Long): String =
            """{"serverSeq":$seq,"eventId":"ev-$seq","deviceId":"dev-b","deviceLabel":"Peer","entityType":"bookmark","syncId":"bm-$seq","bookSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","editionGroupId":"eg-1","op":"upsert","revision":1,"clientUpdatedAtMs":1700000000000,"serverReceivedAtMs":1700000000100,"payload":{}}"""

        fun pullBody(since: Long, limit: Int, total: Long): String {
            val start = (since + 1L).coerceAtLeast(1L)
            val end = minOf(total, since + limit.toLong())
            val events = if (start <= end) (start..end).joinToString(",") { syncEventJson(it) } else ""
            val hasMore = end < total
            return """{"since":$since,"latestSeq":$total,"hasMore":$hasMore,"events":[$events]}"""
        }

        val responses = ArrayDeque<String>().apply {
            add(httpResponse(200, pullBody(0L, 100, 105L)))
            add(httpResponse(200, pullBody(100L, 100, 105L)))
            add(httpResponse(200, pullBody(22L, 1, 105L)))
        }
        val lanApi = ReaderApiV1(
            origin = origin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            lanSocketFactory = {
                val wire = responses.removeFirst()
                Fixed(wire) { raw -> requestLines += raw.substringBefore("\r\n") }
            },
        )

        val page1 = lanApi.pullSyncEvents(sinceSeq = 0L, limit = 100) { true }
        val page2 = lanApi.pullSyncEvents(sinceSeq = page1.events.last().serverSeq, limit = 100) { true }
        val anchor = lanApi.pullSyncEvents(sinceSeq = 22L, limit = 1) { true }

        assertEquals(
            listOf(
                "GET /v1/sync/events?since=0&limit=100 HTTP/1.1",
                "GET /v1/sync/events?since=100&limit=100 HTTP/1.1",
                "GET /v1/sync/events?since=22&limit=1 HTTP/1.1",
            ),
            requestLines,
        )
        assertEquals(100, page1.events.size)
        assertTrue(page1.hasMore)
        assertEquals(5, page2.events.size)
        assertFalse(page2.hasMore)
        assertEquals((101L..105L).toList(), page2.events.map { it.serverSeq })
        assertEquals(listOf(23L), anchor.events.map { it.serverSeq })

        // Verify matching multi-page pull behavior on HTTPS.
        val httpsQueries = mutableListOf<String>()
        val httpsResponses = ArrayDeque<String>().apply {
            add(pullBody(0L, 100, 105L))
            add(pullBody(100L, 100, 105L))
        }
        val httpsApi = ReaderApiV1(
            origin = ReaderOrigin.parse("https://books.example:8443"),
            token = "tls-token",
            connect = { uri ->
                httpsQueries += "${uri.rawPath}?${uri.rawQuery}"
                StubHttpsConnection(uri, 200, httpsResponses.removeFirst().toByteArray(Charsets.UTF_8))
            },
        )
        val tlsPage1 = httpsApi.pullSyncEvents(0L, 100) { true }
        val tlsPage2 = httpsApi.pullSyncEvents(tlsPage1.events.last().serverSeq, 100) { true }
        assertEquals(listOf("/v1/sync/events?since=0&limit=100", "/v1/sync/events?since=100&limit=100"), httpsQueries)
        assertEquals(page2.events.map { it.serverSeq }, tlsPage2.events.map { it.serverSeq })

        // Unrelated routes and malformed/out-of-range queries must be rejected before opening any socket.
        var rejectedSockets = 0
        val rejectedTargets = listOf(
            "/v1/capabilities?since=0&limit=1",
            "/v1/synthesize?since=0&limit=1",
            "/v1/sync/status?since=0&limit=1",
            "/v1/sync/events?",
            "/v1/sync/events?since=-1&limit=10",
            "/v1/sync/events?since=01&limit=10",
            "/v1/sync/events?since=abc&limit=10",
            "/v1/sync/events?since=9999999999999999999&limit=10",
            "/v1/sync/events?since=0&limit=0",
            "/v1/sync/events?since=0&limit=257",
            "/v1/sync/events?since=0",
            "/v1/sync/events?limit=10",
            "/v1/sync/events?since=0&limit=10&extra=1",
            "/v1/sync/events?since=0&since=1&limit=10",
        )
        for (target in rejectedTargets) {
            assertThrows(target, IllegalArgumentException::class.java) {
                LanReaderHttpConnection(origin.uri.resolve(target)) { rejectedSockets++; Fixed("") }
            }
        }
        val postWithQuery = LanReaderHttpConnection(origin.uri.resolve("/v1/sync/events?since=0&limit=10")) {
            rejectedSockets++
            Fixed("")
        }
        postWithQuery.requestMethod = "POST"
        postWithQuery.doOutput = true
        postWithQuery.setFixedLengthStreamingMode(2)
        postWithQuery.outputStream.use { it.write("{}".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { postWithQuery.responseCode }
        postWithQuery.disconnect()
        assertEquals(0, rejectedSockets)
    }

    @Test fun allowsValidatedTraceHeaderOnceOnLanPcmAndOpusSynthesisAndRejectsUnapprovedHeaders() {
        val origin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val traceId = TtsDiagnostics.newTraceId()
        assertNotNull(sanitizeTraceId(traceId))

        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-fp32-speaker84-r4",
            backend = "ort-cpu",
            sampleRate = 24_000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 24_000),
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null)

        // 1. PCM synthesis POST with generated X-Holos-Trace-Id writes header once and streams PCM.
        val pcmWire = buildHttpResponseBytes(
            status = 200,
            body = ByteArray(480 * 2) { if (it % 2 == 0) 0x10 else 0x01 },
            contentType = "audio/pcm",
            extraHeaders = mapOf(
                "X-Holos-Sample-Rate" to "24000",
                "X-Holos-Channels" to "1",
                "X-Holos-Audio-Format" to "pcm_s16le",
                "X-Holos-Voice" to voice.voice,
                "X-Holos-Recipe" to voice.recipe,
                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                HEADER_HOLOS_TRACE_ID to traceId,
            ),
        )
        val pcmRequests = mutableListOf<String>()
        val pcmApi = ReaderApiV1(
            origin = origin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            lanSocketFactory = { FixedBytes(pcmWire) { pcmRequests += it } },
        )
        var pcmFrames = 0L
        pcmApi.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            traceId = traceId,
            onPcm = { pcmFrames += it.size },
        )
        assertEquals(480L, pcmFrames)
        assertEquals(1, pcmRequests.size)
        val pcmTraceLines = pcmRequests[0].lines().filter { it.startsWith("$HEADER_HOLOS_TRACE_ID:", ignoreCase = true) }
        assertEquals(listOf("$HEADER_HOLOS_TRACE_ID: $traceId"), pcmTraceLines)

        // 2. Ogg Opus synthesis POST with generated X-Holos-Trace-Id writes header once and decodes Opus.
        val opusPayload = buildSyntheticOggOpus(preSkip48k = 312, inputRate = 24_000, totalTargetFrames = 480)
        val opusWire = buildHttpResponseBytes(
            status = 200,
            body = opusPayload,
            contentType = "audio/ogg; codecs=opus",
            extraHeaders = mapOf(
                "X-Holos-Sample-Rate" to "24000",
                "X-Holos-Channels" to "1",
                "X-Holos-Audio-Format" to "ogg_opus",
                "X-Holos-Voice" to voice.voice,
                "X-Holos-Recipe" to voice.recipe,
                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
                HEADER_HOLOS_TRACE_ID to traceId,
            ),
        )
        val opusRequests = mutableListOf<String>()
        val opusApi = ReaderApiV1(
            origin = origin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            createOpusPacketDecoder = { syntheticOpusPacketDecoder() },
            lanSocketFactory = { FixedBytes(opusWire) { opusRequests += it } },
        )
        var opusFrames = 0L
        opusApi.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            deviceHasOpusDecoder = { true },
            traceId = traceId,
            onPcm = { opusFrames += it.size },
        )
        assertEquals(480L, opusFrames)
        assertEquals(1, opusRequests.size)
        val opusTraceLines = opusRequests[0].lines().filter { it.startsWith("$HEADER_HOLOS_TRACE_ID:", ignoreCase = true) }
        assertEquals(listOf("$HEADER_HOLOS_TRACE_ID: $traceId"), opusTraceLines)

        // 3. Discovery and untraced synthesis requests still work without sending X-Holos-Trace-Id.
        val capsJson = """{"apiVersion":1,"maxTextCodePoints":2000,"live":{"voice":"holos-uk","recipe":"holos-fp32-speaker84-r4","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["prepared-uk-v1"]},"offline":null}"""
        val discoveryWire = buildHttpResponseBytes(200, capsJson.toByteArray(Charsets.UTF_8))
        val discoveryRequests = mutableListOf<String>()
        val discoveryApi = ReaderApiV1(
            origin = origin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            lanSocketFactory = { FixedBytes(discoveryWire) { discoveryRequests += it } },
        )
        val discovered = discoveryApi.discover()
        assertEquals("holos-uk", discovered.live.voice)
        assertFalse(discoveryRequests[0].contains(HEADER_HOLOS_TRACE_ID, ignoreCase = true))

        val untracedRequests = mutableListOf<String>()
        val untracedApi = ReaderApiV1(
            origin = origin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            lanSocketFactory = { FixedBytes(pcmWire) { untracedRequests += it } },
        )
        var untracedFrames = 0L
        untracedApi.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            traceId = null,
            onPcm = { untracedFrames += it.size },
        )
        assertEquals(480L, untracedFrames)
        assertFalse(untracedRequests[0].contains(HEADER_HOLOS_TRACE_ID, ignoreCase = true))

        // 4. Unrelated unapproved headers, invalid trace values, and trace headers on non-synthesis routes are rejected.
        fun assertHeaderRejected(path: String, method: String, headerName: String, headerValue: String) {
            val sink = Fixed(httpResponse(200, "{}"))
            val conn = LanReaderHttpConnection(origin.uri.resolve(path)) { sink }
            conn.requestMethod = method
            if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(2)
                conn.outputStream.use { it.write("{}".toByteArray()) }
            }
            conn.setRequestProperty(headerName, headerValue)
            assertThrows("$method $path $headerName=$headerValue", IllegalArgumentException::class.java) {
                conn.responseCode
            }
            assertEquals(0, sink.request.size())
            conn.disconnect()
        }
        assertHeaderRejected("/v1/synthesize", "POST", "X-Unapproved-Header", "1")
        assertHeaderRejected("/v1/synthesize", "POST", HEADER_HOLOS_TRACE_ID, "invalid trace value")
        assertHeaderRejected("/v1/synthesize", "POST", HEADER_HOLOS_TRACE_ID, "a".repeat(65))
        assertHeaderRejected("/v1/capabilities", "GET", HEADER_HOLOS_TRACE_ID, traceId)
    }

    @Test fun lanErrorBodiesMatchHttpsForBusyRetriesSpoolAndTypedErrors() {
        val lanOrigin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val tlsOrigin = ReaderOrigin.parse("https://books.example:8443")
        val voice = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-fp32-speaker84-r4",
            backend = "ort-cpu",
            sampleRate = 24_000,
            acceptsPreparedText = true,
            supportsOggOpus = true,
            opusProfile = ReaderOpusProfile(inputSampleRate = 24_000),
        )
        val caps = ReaderCapabilities(maxTextCodePoints = 2000, live = voice, offline = null)

        val busyWire = buildHttpResponseBytes(
            status = 503,
            body = """{"error":"synthesis_busy"}""".toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Retry-After" to "1"),
        )
        val pcmWire = buildHttpResponseBytes(
            status = 200,
            body = ByteArray(480 * 2) { if (it % 2 == 0) 0x10 else 0x01 },
            contentType = "audio/pcm",
            extraHeaders = mapOf(
                "X-Holos-Sample-Rate" to "24000",
                "X-Holos-Channels" to "1",
                "X-Holos-Audio-Format" to "pcm_s16le",
                "X-Holos-Voice" to voice.voice,
                "X-Holos-Recipe" to voice.recipe,
                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
            ),
        )
        val opusWire = buildHttpResponseBytes(
            status = 200,
            body = buildSyntheticOggOpus(preSkip48k = 312, inputRate = 24_000, totalTargetFrames = 480),
            contentType = "audio/ogg; codecs=opus",
            extraHeaders = mapOf(
                "X-Holos-Sample-Rate" to "24000",
                "X-Holos-Channels" to "1",
                "X-Holos-Audio-Format" to "ogg_opus",
                "X-Holos-Voice" to voice.voice,
                "X-Holos-Recipe" to voice.recipe,
                "X-Holos-Text-Mode" to READER_PREPARED_TEXT_MODE,
            ),
        )

        // 1. PCM over LAN: 503 synthesis_busy + Retry-After: 1 -> 200 retries once and emits audio once.
        val pcmQueue = ArrayDeque<ByteArray>().apply { add(busyWire); add(pcmWire) }
        var pcmSleptMs = 0L
        var pcmAttempts = 0
        val pcmLanApi = ReaderApiV1(
            origin = lanOrigin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            sleepMillis = { pcmSleptMs += it },
            lanSocketFactory = { pcmAttempts++; FixedBytes(pcmQueue.removeFirst()) },
        )
        var pcmFrames = 0L
        pcmLanApi.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
            onPcm = { pcmFrames += it.size },
        )
        assertEquals(2, pcmAttempts)
        assertEquals(1000L, pcmSleptMs)
        assertEquals(480L, pcmFrames)

        // 2. Opus over LAN: 503 synthesis_busy + Retry-After: 1 -> 200 retries once and emits audio once.
        val opusQueue = ArrayDeque<ByteArray>().apply { add(busyWire); add(opusWire) }
        var opusSleptMs = 0L
        var opusAttempts = 0
        val opusLanApi = ReaderApiV1(
            origin = lanOrigin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            createOpusPacketDecoder = { syntheticOpusPacketDecoder() },
            sleepMillis = { opusSleptMs += it },
            lanSocketFactory = { opusAttempts++; FixedBytes(opusQueue.removeFirst()) },
        )
        var opusFrames = 0L
        opusLanApi.streamBlock(
            capabilities = caps,
            text = "Привіт.",
            speed = 1.0f,
            cancel = ReaderRequestCancellation(),
            stressify = { it },
            awaitPlayback = { true },
            maySendText = { true },
            liveTransportPolicy = LiveTransportPolicy.DATA_SAVER,
            deviceHasOpusDecoder = { true },
            onPcm = { opusFrames += it.size },
        )
        assertEquals(2, opusAttempts)
        assertEquals(1000L, opusSleptMs)
        assertEquals(480L, opusFrames)

        // 3. Stop during Retry-After backoff cancels immediately without issuing a second LAN request.
        var stopped = false
        var cancelAttempts = 0
        val cancelLanApi = ReaderApiV1(
            origin = lanOrigin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            sleepMillis = { stopped = true },
            lanSocketFactory = { cancelAttempts++; FixedBytes(busyWire) },
        )
        var emittedAfterStop = 0L
        assertThrows(InterruptedIOException::class.java) {
            cancelLanApi.streamBlock(
                capabilities = caps,
                text = "Привіт.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation { stopped },
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                liveTransportPolicy = LiveTransportPolicy.HIGH_QUALITY,
                onPcm = { emittedAfterStop += it.size },
            )
        }
        assertEquals(1, cancelAttempts)
        assertEquals(0L, emittedAfterStop)

        // 4. 503 job_spool_unavailable returns JOB_SPOOL_UNAVAILABLE without busy retry on both LAN and HTTPS.
        val spoolBody = """{"error":"job_spool_unavailable"}""".toByteArray(Charsets.UTF_8)
        var spoolAttempts = 0
        val spoolLanApi = ReaderApiV1(
            origin = lanOrigin,
            token = "lan-token",
            allowPrivateLanHttp = true,
            sleepMillis = { error("Spool failure must not sleep/retry") },
            lanSocketFactory = { spoolAttempts++; FixedBytes(buildHttpResponseBytes(503, spoolBody, extraHeaders = mapOf("Retry-After" to "1"))) },
        )
        val spoolLanErr = assertThrows(ReaderApiException::class.java) {
            spoolLanApi.request("/v1/chapter-jobs/0123456789abcdef", "application/json", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }, method = "PUT", successCode = 202) { _, _ -> }
        }
        assertEquals(1, spoolAttempts)
        assertEquals(ReaderApiProblem.JOB_SPOOL_UNAVAILABLE, spoolLanErr.problem)
        assertEquals("job_spool_unavailable", spoolLanErr.errorCode)

        val spoolTlsApi = ReaderApiV1(
            origin = tlsOrigin,
            token = "tls-token",
            connect = { uri -> StubHttpsConnection(uri, 503, spoolBody, mapOf("Content-Type" to "application/json", "Retry-After" to "1")) },
        )
        val spoolTlsErr = assertThrows(ReaderApiException::class.java) {
            spoolTlsApi.request("/v1/chapter-jobs/0123456789abcdef", "application/json", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }, method = "PUT", successCode = 202) { _, _ -> }
        }
        assertEquals(spoolTlsErr.problem, spoolLanErr.problem)
        assertEquals(spoolTlsErr.errorCode, spoolLanErr.errorCode)

        // 5. Typed 400, 422, and 507 errors decode identically on LAN and HTTPS.
        val typedCases = listOf(
            Triple(400, "invalid_narration_control", ReaderApiProblem.NARRATION_CONTROLS_INVALID),
            Triple(400, "unsupported_narration_control", ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE),
            Triple(422, "unsupported_audio_format", ReaderApiProblem.INCOMPATIBLE),
            Triple(422, "contextual_stress_unavailable", ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE),
            Triple(422, "emotion_unavailable", ReaderApiProblem.EMOTION_UNAVAILABLE),
            Triple(422, "private_voice_unavailable", ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE),
        )
        for ((status, code, expectedProblem) in typedCases) {
            val payload = """{"error":"$code"}""".toByteArray(Charsets.UTF_8)
            val lanErr = assertThrows("$status/$code LAN", ReaderApiException::class.java) {
                ReaderApiV1(
                    origin = lanOrigin,
                    token = "lan-token",
                    allowPrivateLanHttp = true,
                    lanSocketFactory = { FixedBytes(buildHttpResponseBytes(status, payload)) },
                ).request("/v1/synthesize", "audio/pcm", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }) { _, _ -> }
            }
            val tlsErr = assertThrows("$status/$code HTTPS", ReaderApiException::class.java) {
                ReaderApiV1(
                    origin = tlsOrigin,
                    token = "tls-token",
                    connect = { uri -> StubHttpsConnection(uri, status, payload) },
                ).request("/v1/synthesize", "audio/pcm", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }) { _, _ -> }
            }
            assertEquals(expectedProblem, lanErr.problem)
            assertEquals(tlsErr.problem, lanErr.problem)
            assertEquals(status, lanErr.httpStatus)
        }

        // 507 sync_storage_full remains identical on LAN and HTTPS.
        val storageFullPayload = """{"error":"sync_storage_full"}""".toByteArray(Charsets.UTF_8)
        val lan507 = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(
                origin = lanOrigin,
                token = "lan-token",
                allowPrivateLanHttp = true,
                lanSocketFactory = { FixedBytes(buildHttpResponseBytes(507, storageFullPayload)) },
            ).pushSyncEvents("{}") { true }
        }
        val tls507 = assertThrows(ReaderApiException::class.java) {
            ReaderApiV1(
                origin = tlsOrigin,
                token = "tls-token",
                connect = { uri -> StubHttpsConnection(uri, 507, storageFullPayload) },
            ).pushSyncEvents("{}") { true }
        }
        assertEquals(ReaderApiProblem.SYNC_STORAGE_FULL, lan507.problem)
        assertEquals(tls507.problem, lan507.problem)
    }

    @Test fun lanAndHttpsErrorDecodingHandlesEmptyMalformedAndOverBudgetBodiesIdentically() {
        val lanOrigin = ReaderOrigin.parsePrivateLanAddress("192.168.1.42:8010")
        val tlsOrigin = ReaderOrigin.parse("https://books.example:8443")

        val overBudgetJson = ("""{"error":"synthesis_busy","pad":"""" + "x".repeat(1200) + """"}""").toByteArray(Charsets.UTF_8)
        val invalidUtf8 = byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '}'.code.toByte())

        data class BodyCase(val name: String, val body: ByteArray, val contentType: String = "application/json", val chunked: Boolean = false)
        val cases = listOf(
            BodyCase("empty", byteArrayOf()),
            BodyCase("malformed_json", "{not-json".toByteArray(Charsets.UTF_8)),
            BodyCase("non_json_mime", """{"error":"job_spool_unavailable"}""".toByteArray(Charsets.UTF_8), contentType = "text/plain"),
            BodyCase("invalid_utf8", invalidUtf8),
            BodyCase("over_budget_fixed", overBudgetJson),
            BodyCase("over_budget_chunked", overBudgetJson, chunked = true),
        )

        fun buildChunkedWire(status: Int, body: ByteArray, contentType: String): ByteArray {
            val head = "HTTP/1.1 $status Test\r\nContent-Type: $contentType\r\nTransfer-Encoding: chunked\r\n\r\n"
            val chunkSize = body.size.toString(16)
            return head.toByteArray(Charsets.US_ASCII) +
                "$chunkSize\r\n".toByteArray(Charsets.US_ASCII) +
                body +
                "\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII)
        }

        for (status in listOf(400, 422, 503)) {
            val expectedProblem = if (status == 503) ReaderApiProblem.BUSY else ReaderApiProblem.SERVER
            for (c in cases) {
                val lanWire = if (c.chunked) {
                    buildChunkedWire(status, c.body, c.contentType)
                } else {
                    buildHttpResponseBytes(status, c.body, contentType = c.contentType)
                }
                val lanErr = assertThrows("$status/${c.name} LAN", ReaderApiException::class.java) {
                    ReaderApiV1(
                        origin = lanOrigin,
                        token = "lan-token",
                        allowPrivateLanHttp = true,
                        lanSocketFactory = { FixedBytes(lanWire) },
                    ).request("/v1/synthesize", "audio/pcm", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }) { _, _ -> }
                }
                val tlsHeaders = buildMap {
                    put("Content-Type", c.contentType)
                    if (c.chunked) put("Content-Length", "-1")
                }
                val tlsErr = assertThrows("$status/${c.name} HTTPS", ReaderApiException::class.java) {
                    ReaderApiV1(
                        origin = tlsOrigin,
                        token = "tls-token",
                        connect = { uri -> StubHttpsConnection(uri, status, c.body, tlsHeaders) },
                    ).request("/v1/synthesize", "audio/pcm", "{}".toByteArray(), ReaderRequestCancellation(), maySendText = { true }) { _, _ -> }
                }
                assertEquals("$status/${c.name} problem", expectedProblem, lanErr.problem)
                assertEquals("$status/${c.name} parity", tlsErr.problem, lanErr.problem)
                assertNull("$status/${c.name} lan errorCode", lanErr.errorCode)
                assertNull("$status/${c.name} tls errorCode", tlsErr.errorCode)
            }
        }
    }

    private fun buildHttpResponseBytes(
        status: Int,
        body: ByteArray,
        contentType: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(" Test\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        return header + body
    }

    private fun oggPage(granulePos: Long, seqNo: Int, headerType: Int, packet: ByteArray): ByteArray {
        val segs = mutableListOf<Int>()
        var rem = packet.size
        while (rem >= 255) {
            segs += 255
            rem -= 255
        }
        segs += rem
        val hdr = ByteArray(27 + segs.size)
        "OggS".toByteArray(Charsets.US_ASCII).copyInto(hdr, 0)
        hdr[4] = 0
        hdr[5] = headerType.toByte()
        for (i in 0 until 8) hdr[6 + i] = ((granulePos ushr (i * 8)) and 0xFFL).toByte()
        hdr[14] = 1
        for (i in 0 until 4) hdr[18 + i] = ((seqNo ushr (i * 8)) and 0xFF).toByte()
        hdr[26] = segs.size.toByte()
        for (i in segs.indices) hdr[27 + i] = segs[i].toByte()
        val page = hdr + packet
        var crc = 0
        for (b in page) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        for (i in 0 until 4) page[22 + i] = ((crc ushr (i * 8)) and 0xFF).toByte()
        return page
    }

    private fun buildSyntheticOggOpus(preSkip48k: Int, inputRate: Int, totalTargetFrames: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = 1
        head[10] = (preSkip48k and 0xFF).toByte()
        head[11] = ((preSkip48k ushr 8) and 0xFF).toByte()
        head[12] = (inputRate and 0xFF).toByte()
        head[13] = ((inputRate ushr 8) and 0xFF).toByte()
        head[14] = ((inputRate ushr 16) and 0xFF).toByte()
        head[15] = ((inputRate ushr 24) and 0xFF).toByte()
        out.write(oggPage(0L, 0, 0x02, head))
        val tags = "OpusTags".toByteArray(Charsets.US_ASCII) + ByteArray(12)
        out.write(oggPage(0L, 1, 0x00, tags))
        val scale = 48000 / inputRate
        val target48k = preSkip48k.toLong() + totalTargetFrames.toLong() * scale
        val pktFrames48k = 960L
        val packetCount = ((target48k + pktFrames48k - 1L) / pktFrames48k).toInt().coerceAtLeast(1)
        for (i in 0 until packetCount) {
            val isLast = i == packetCount - 1
            val gpos = if (isLast) target48k else (i + 1) * pktFrames48k
            val payload = byteArrayOf(0xFC.toByte(), (i and 0xFF).toByte())
            out.write(oggPage(gpos, 2 + i, if (isLast) 0x04 else 0x00, payload))
        }
        return out.toByteArray()
    }

    private fun syntheticOpusPacketDecoder(): OpusPacketDecoder = object : OpusPacketDecoder {
        override fun configureAndStart(opusHead: ByteArray) {}
        override fun decodePacket(
            packet: ByteArray,
            cancel: ReaderRequestCancellation,
            onPcm48kBytes: (ByteArray, Int) -> Unit,
        ) {
            cancel.check()
            val pcm48k = ByteArray(960 * 2) { if (it % 2 == 0) 0x10 else 0x01 }
            onPcm48kBytes(pcm48k, pcm48k.size)
        }
        override fun finish(cancel: ReaderRequestCancellation, onPcm48kBytes: (ByteArray, Int) -> Unit) {}
        override fun close() {}
    }

    private class FixedBytes(
        wire: ByteArray,
        private val onCloseRequest: ((String) -> Unit)? = null,
    ) : Socket() {
        val request = ByteArrayOutputStream()
        var peer: SocketAddress? = null
        var closedForTest = false
        private val response = ByteArrayInputStream(wire)
        override fun connect(endpoint: SocketAddress?, timeout: Int) { peer = endpoint }
        override fun setSoTimeout(timeout: Int) {}
        override fun getInputStream() = response
        override fun getOutputStream() = request
        override fun close() {
            if (!closedForTest) {
                closedForTest = true
                onCloseRequest?.invoke(request.toString(Charsets.US_ASCII.name()))
            }
        }
    }

    private fun httpResponse(
        status: Int,
        body: String,
        contentType: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return buildString {
            append("HTTP/1.1 ").append(status).append(" Test\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n\r\n")
            append(body)
        }
    }

    private class StubHttpsConnection(
        uri: URI,
        private val status: Int,
        private val body: ByteArray,
        private val headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
    ) : HttpsURLConnection(uri.toURL()) {
        override fun getResponseCode(): Int = status
        override fun getHeaderField(name: String?): String? {
            if (name == null) return null
            if (name.equals("Content-Length", ignoreCase = true)) {
                return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: body.size.toString()
            }
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }
        override fun getContentLengthLong(): Long = getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        override fun getInputStream() = if (status < 400) ByteArrayInputStream(body) else throw java.io.IOException("HTTP $status")
        override fun getErrorStream() = if (status >= 400) ByteArrayInputStream(body) else null
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class Fixed(
        wire: String,
        private val onCloseRequest: ((String) -> Unit)? = null,
    ) : Socket() {
        val request = ByteArrayOutputStream()
        var peer: SocketAddress? = null
        var closedForTest = false
        private val response = ByteArrayInputStream(wire.toByteArray(Charsets.US_ASCII))
        override fun connect(endpoint: SocketAddress?, timeout: Int) { peer = endpoint }
        override fun setSoTimeout(timeout: Int) {}
        override fun getInputStream() = response
        override fun getOutputStream() = request
        override fun close() {
            if (!closedForTest) {
                closedForTest = true
                onCloseRequest?.invoke(request.toString(Charsets.US_ASCII.name()))
            }
        }
    }
}
