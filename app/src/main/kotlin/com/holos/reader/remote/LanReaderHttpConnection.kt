package com.holos.reader.remote

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale

/** Single-origin transport for Reader API only. Never uses platform cleartext policy, DNS, proxies, redirects or pooling. */
internal class LanReaderHttpConnection(
    private val uri: URI,
    private val boundSocket: (InetAddress) -> Socket,
) : HttpURLConnection(uri.toURL()) {
    private val destination = requireNotNull(privateReaderIp(requireNotNull(uri.host)))
    private val requestBody = ByteArrayOutputStream()
    private val lock = Any()
    @Volatile private var closed = false
    private var socket: Socket? = null
    private var responseHeaders = emptyMap<String, String>()
    private lateinit var responseBody: InputStream

    init {
        require(uri.scheme == "http" && uri.userInfo == null && uri.fragment == null &&
            (uri.port in 1..65535 || uri.port == -1))
        require(uri.rawPath.startsWith("/v1/") && uri.rawPath.all { it in '!'..'~' })
        require(uri.rawQuery == null || (uri.rawPath == SYNC_EVENTS_PATH && isValidSyncPullQuery(uri.rawQuery)))
    }

    override fun usingProxy(): Boolean = false

    override fun getOutputStream(): OutputStream {
        check(!connected && !closed && !usingProxy() && doOutput)
        val expected = fixedContentLengthLong.takeIf { it >= 0 } ?: fixedContentLength.toLong()
        require(expected in 1..MAX_UPLOAD)
        return object : OutputStream() {
            override fun write(value: Int) {
                if (requestBody.size() >= expected) malformed()
                requestBody.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length.toLong() + requestBody.size() > expected) malformed()
                requestBody.write(bytes, offset, length)
            }
        }
    }

    override fun connect() {
        if (connected) return
        if (closed) throw InterruptedIOException()
        require(requestMethod in setOf("GET", "POST", "PUT", "DELETE"))
        require(uri.rawQuery == null || requestMethod == "GET")
        val headersBeforeConnect = requestProperties
        val body = requestBody.toByteArray()
        if (doOutput) {
            val expected = fixedContentLengthLong.takeIf { it >= 0 } ?: fixedContentLength.toLong()
            require(expected == body.size.toLong() && expected in 1..MAX_UPLOAD)
        } else {
            require(body.isEmpty())
        }
        val opened = boundSocket(destination)
        synchronized(lock) {
            if (closed) {
                opened.close()
                throw InterruptedIOException()
            }
            socket = opened
        }
        opened.soTimeout = readTimeout
        val family = if (destination is Inet6Address) 6 else 4
        try {
            opened.connect(InetSocketAddress(destination, uri.port.takeIf { it != -1 } ?: 80), connectTimeout)
            ReaderLanDiagnostics.transport("tcp_connected", family)
        } catch (err: IOException) {
            val denied = readerLanPolicyDenied(err)
            ReaderLanDiagnostics.transport(if (denied) "connect_denied" else "connect_failed", family)
            if (denied) throw ReaderApiException(ReaderApiProblem.LAN_POLICY_DENIED) else throw err
        } catch (_: SecurityException) {
            ReaderLanDiagnostics.transport("connect_denied", family)
            throw ReaderApiException(ReaderApiProblem.LAN_POLICY_DENIED)
        }
        val requestTarget = if (uri.rawQuery != null) "${uri.rawPath}?${uri.rawQuery}" else uri.rawPath
        val seenHeaders = HashSet<String>()
        val head = buildString {
            append(requestMethod).append(' ').append(requestTarget).append(" HTTP/1.1\r\n")
            append("Host: ").append(uri.rawAuthority).append("\r\nConnection: close\r\n")
            for ((name, values) in headersBeforeConnect) {
                val lowerName = name.lowercase(Locale.ROOT)
                require(lowerName in REQUEST_HEADERS && seenHeaders.add(lowerName) && values.size == 1 && values[0].all { it in ' '..'~' })
                if (lowerName == TRACE_ID_HEADER) {
                    require(requestMethod == "POST" && uri.rawPath == SYNTHESIZE_PATH && sanitizeTraceId(values[0]) == values[0])
                }
                append(name).append(": ").append(values[0]).append("\r\n")
            }
            if (doOutput) append("Content-Length: ").append(body.size).append("\r\n")
            append("\r\n")
        }
        val output = opened.getOutputStream()
        output.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()

        val input = BufferedInputStream(opened.getInputStream())
        val status = STATUS.matchEntire(input.strictLine())?.groupValues?.get(1)?.toInt() ?: malformed()
        if (status !in 200..599) malformed()  // no intermediate responses in Reader API
        val received = mutableMapOf<String, String>()
        var headerBytes = 0
        while (true) {
            val line = input.strictLine()
            headerBytes += line.length + 2
            if (headerBytes > MAX_HEADERS || received.size >= 64) malformed()
            if (line.isEmpty()) break
            val name = line.substringBefore(':').lowercase(Locale.ROOT)
            val value = line.substringAfter(':', "").trim()
            if (':' !in line || !HEADER_NAME.matches(name) || name in received) malformed()
            received[name] = value
        }
        val transfer = received["transfer-encoding"]
        val length = received["content-length"]?.let {
            if (!DECIMAL_LENGTH.matches(it)) malformed()
            it.toLong().takeIf { n -> n in 0..MAX_DOWNLOAD } ?: malformed()
        }
        if (transfer != null && (length != null || !transfer.equals("chunked", ignoreCase = true))) malformed()
        responseBody = when {
            transfer != null -> ReaderChunkedBody(input)
            length != null -> ReaderFixedBody(input, length)
            status == 204 || status == 304 || status >= 300 -> java.io.ByteArrayInputStream(byteArrayOf())
            else -> malformed() // do not treat a connection close as a complete success
        }
        responseHeaders = received
        responseCode = status
        connected = true
    }

    override fun getResponseCode(): Int {
        connect()
        return responseCode
    }

    override fun getHeaderField(name: String?): String? {
        connect()
        return name?.lowercase(Locale.ROOT)?.let(responseHeaders::get)
    }

    override fun getContentLengthLong(): Long = getHeaderField("Content-Length")?.toLong() ?: -1L

    override fun getInputStream(): InputStream {
        connect()
        return responseBody
    }

    override fun getErrorStream(): InputStream? =
        if (connected && responseCode >= 400) responseBody else null

    override fun disconnect() {
        val current = synchronized(lock) {
            closed = true
            socket.also { socket = null }
        }
        current?.close()
    }

    private class ReaderFixedBody(private val input: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val next = input.read()
            if (next < 0) throw EOFException()
            remaining--
            return next
        }
        override fun read(dst: ByteArray, start: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val read = input.read(dst, start, minOf(remaining, count.toLong()).toInt())
            if (read < 0) throw EOFException()
            remaining -= read
            return read
        }
        override fun close() = input.close()
    }

    private class ReaderChunkedBody(private val input: InputStream) : InputStream() {
        private var size = 0L
        private var completed = false
        private var needsTerminator = false
        private var total = 0L
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255

        override fun read(dst: ByteArray, start: Int, count: Int): Int {
            if (count == 0) return 0
            if (completed) return -1
            if (size == 0L) {
                if (needsTerminator && (input.read() != 13 || input.read() != 10)) malformed()
                val wire = input.strictLine()
                if (!CHUNK_SIZE.matches(wire)) malformed()
                size = wire.toLong(16)
                if (size == 0L) {
                    if (input.strictLine().isNotEmpty()) malformed() // Reader API emits no trailers
                    completed = true
                    return -1
                }
                total += size
                if (total > MAX_DOWNLOAD) malformed()
            }
            val read = input.read(dst, start, minOf(size, count.toLong()).toInt())
            if (read < 0) throw EOFException()
            size -= read
            needsTerminator = true
            return read
        }

        override fun close() = input.close()
    }

    private companion object {
        const val SYNC_EVENTS_PATH = "/v1/sync/events"
        const val SYNTHESIZE_PATH = "/v1/synthesize"
        val TRACE_ID_HEADER = HEADER_HOLOS_TRACE_ID.lowercase(Locale.ROOT)
        val SYNC_NON_NEGATIVE_INT = Regex("0|[1-9][0-9]{0,18}")
        val SYNC_POSITIVE_INT = Regex("[1-9][0-9]{0,2}")
        val REQUEST_HEADERS = setOf(
            "accept", "accept-encoding", "authorization", "content-type",
            "x-holos-voice-catalog", TRACE_ID_HEADER,
        )
        val STATUS = Regex("HTTP/1\\.[01] ([0-9]{3})(?: .*)?")
        val HEADER_NAME = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
        val DECIMAL_LENGTH = Regex("[0-9]{1,12}")
        val CHUNK_SIZE = Regex("[0-9a-fA-F]{1,8}")
        const val MAX_HEADERS = 32 * 1024
        const val MAX_UPLOAD = 2L * 1024 * 1024
        const val MAX_DOWNLOAD = 256L * 1024 * 1024 + 44

        fun isValidSyncPullQuery(query: String): Boolean {
            if (query.isEmpty() || !query.all { it in '!'..'~' }) return false
            val params = mutableMapOf<String, String>()
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0 || eq == part.lastIndex) return false
                val key = part.substring(0, eq)
                val value = part.substring(eq + 1)
                if (key in params) return false
                params[key] = value
            }
            if (params.keys != setOf("since", "limit")) return false
            val since = params["since"] ?: return false
            val limit = params["limit"] ?: return false
            if (!SYNC_NON_NEGATIVE_INT.matches(since) || since.toLongOrNull()?.let { it >= 0L } != true) return false
            if (!SYNC_POSITIVE_INT.matches(limit) || limit.toIntOrNull()?.let { it in 1..256 } != true) return false
            return true
        }

        fun malformed(): Nothing = throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)

        fun InputStream.strictLine(): String {
            val line = StringBuilder()
            while (line.length <= 8192) {
                val byte = read()
                if (byte == 13) {
                    if (read() != 10) malformed()
                    return line.toString()
                }
                if (byte !in 32..126) malformed()
                line.append(byte.toChar())
            }
            malformed()
        }
    }
}
