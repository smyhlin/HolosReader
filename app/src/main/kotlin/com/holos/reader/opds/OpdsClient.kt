package com.holos.reader.opds

import com.holos.reader.util.BoundedJson

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

internal class OpdsHttpException(
    val status: Int,
    val authDocument: OpdsAuthDocument? = null,
    val retryAfterMillis: Long? = null,
    val responseUrl: URI? = null,
    val errorCode: String? = null,
) : IOException("Catalog HTTP status $status")

private fun extractOpdsErrorCode(bodyText: String?): String? {
    if (bodyText.isNullOrBlank()) return null
    return runCatching { BoundedJson(bodyText).read()["error"] as? String }.getOrNull()
}

internal fun isOpdsStaleEditionAcquisitionError(origin: URI, error: Throwable): Boolean =
    (error is OpdsHttpException && error.status == 410 && error.errorCode == "opds_edition_changed" &&
        error.responseUrl?.let { sameOrigin(origin, it) } == true) ||
        error is OpdsEditionMismatchException

internal class OpdsLimitException : IOException("OPDS response exceeds size limit")
internal open class OpdsChecksumMismatchException(
    val expectedSha256: String,
    val actualSha256: String,
) : IOException("OPDS EPUB checksum mismatch (expected $expectedSha256, got $actualSha256)")

internal class OpdsEditionMismatchException(
    expectedSha256: String,
    actualSha256: String,
    val responseUrl: URI? = null,
) : OpdsChecksumMismatchException(expectedSha256, actualSha256)

internal fun parseRetryAfterMillis(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
    val trimmed = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toLongOrNull()
    if (seconds != null) {
        return (seconds.coerceAtLeast(0L) * 1_000L).coerceAtMost(3_600_000L)
    }
    return try {
        val targetMs = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        (targetMs - nowMillis).coerceIn(0L, 3_600_000L)
    } catch (_: Exception) {
        null
    }
}

/** Cancellation actively closes a blocked socket, as well as preventing later redirects/search requests. */
internal class OpdsRequest {
    private val cancelled = AtomicBoolean()
    private val active = AtomicReference<HttpURLConnection?>()

    fun cancel() {
        cancelled.set(true)
        val connection = active.getAndSet(null) ?: return
        // Some HTTPS implementations wait for an in-flight read during disconnect. The
        // cancellation flag is immediate; socket teardown must never block Android's UI.
        Thread({ runCatching { connection.disconnect() } }, "HolosOpdsCancel").apply {
            isDaemon = true
            start()
        }
    }

    fun isCancelled(): Boolean = cancelled.get() || Thread.currentThread().isInterrupted

    fun check(deadline: Long) {
        if (isCancelled()) throw InterruptedIOException("OPDS request cancelled")
        if (System.nanoTime() - deadline >= 0) throw java.net.SocketTimeoutException("OPDS request timed out")
    }

    fun attach(connection: HttpURLConnection, deadline: Long) {
        active.set(connection)
        check(deadline)
    }

    fun detach(connection: HttpURLConnection) { active.compareAndSet(connection, null) }
}

internal data class WebDocument(
    val contentType: String?,
    val status: Int,
    val etag: String?,
    val lastModified: String?,
    val contentSha256: String? = null,
)

private class Sha256VerifyingInputStream(
    private val delegate: InputStream,
    private val expectedSha256: String,
    private val isSelectedEdition: Boolean = false,
    private val responseUrl: URI? = null,
) : InputStream() {
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    private var verified = false

    private fun verifyAtEof() {
        if (verified) return
        verified = true
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            if (isSelectedEdition) {
                throw OpdsEditionMismatchException(expectedSha256, actual, responseUrl)
            }
            throw OpdsChecksumMismatchException(expectedSha256, actual)
        }
    }

    override fun read(): Int {
        val b = delegate.read()
        if (b < 0) verifyAtEof() else digest.update(b.toByte())
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n < 0) verifyAtEof() else if (n > 0) digest.update(b, off, n)
        return n
    }

    override fun close() = delegate.close()
}

internal class OpdsClient(
    internal val origin: URI,
    username: String = "",
    password: String = "",
    private val allowLoopbackHttp: Boolean = false,
    private val connect: (URI) -> HttpURLConnection = { uri ->
        val conn = uri.toURL().openConnection()
        if (uri.scheme.equals("https", ignoreCase = true)) conn as HttpsURLConnection else conn as HttpURLConnection
    },
) {
    private val source: URI get() = origin
    internal val accountName = username
    // Each authenticated session starts with a fresh artwork namespace.
    internal val privateArtworkScope = username.takeIf(String::isNotBlank)?.let { java.util.UUID.randomUUID().toString() }
    init {
        requireWebUri(origin, allowLoopbackHttp)
        require(':' !in username && (username.isNotBlank() || password.isEmpty()) &&
            username.none { it.isISOControl() } && password.none { it == '\r' || it == '\n' }
        ) { "Invalid OPDS username" }
    }

    private val auth = username.takeIf(String::isNotBlank)?.let {
        "Basic " + Base64.getEncoder().encodeToString("$it:$password".toByteArray(Charsets.UTF_8))
    }

    fun withCredentials(username: String, password: String): OpdsClient =
        OpdsClient(origin, username, password, allowLoopbackHttp, connect)

    fun feed(url: URI, request: OpdsRequest = OpdsRequest()): OpdsFeed = get(
        url, "application/opds+json, application/atom+xml;q=0.9, application/opds-publication+json;q=0.8, application/xml;q=0.5, text/xml;q=0.5",
        2L * 1024 * 1024, 45, request,
    ) { input, effective, _ -> OpdsCatalog.feed(input, effective) }

    fun search(link: OpdsSearch, query: String, request: OpdsRequest = OpdsRequest()): OpdsFeed {
        require(query.isNotBlank() && query.length <= 1024) { "Invalid OPDS search query" }
        val url = when (link) {
            is OpdsSearch.Description -> get(
                link.url, "application/opensearchdescription+xml, application/xml, text/xml", 128L * 1024, 45, request,
            ) { input, effective, _ -> OpdsCatalog.search(input, effective, query) }
            is OpdsSearch.Template -> OpdsCatalog.searchUrl(link.base, link.href, query)
                ?: throw IOException("Unsupported OPDS search URL")
            is OpdsSearch.UriTemplate -> OpdsJsonCatalog.searchUrl(link.base, link.href, query)
                ?: throw IOException("Unsupported OPDS search URL")
        }
        return feed(url, request)
    }

    fun <T> acquire(
        url: URI,
        request: OpdsRequest = OpdsRequest(),
        expectedSha256: String? = null,
        consume: (InputStream) -> T,
    ): T = get(url, "application/epub+zip, application/octet-stream", 512L * 1024 * 1024, 300, request) { input, responseUrl, response ->
        val selectedSha = expectedSha256?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val responseSha = response.contentSha256
        if (selectedSha != null && responseSha != null && !selectedSha.equals(responseSha, ignoreCase = true)) {
            throw OpdsEditionMismatchException(selectedSha, responseSha, responseUrl)
        }
        val effectiveSha = selectedSha ?: responseSha
        val stream = if (!effectiveSha.isNullOrBlank()) {
            Sha256VerifyingInputStream(input, effectiveSha, isSelectedEdition = selectedSha != null, responseUrl = responseUrl)
        } else {
            input
        }
        consume(stream)
    }

    fun <T> acquireAny(
        urls: List<URI>,
        request: OpdsRequest = OpdsRequest(),
        expectedSha256: String? = null,
        consume: (InputStream) -> T,
    ): T {
        require(urls.isNotEmpty()) { "No EPUB acquisition URL" }
        var lastError: Throwable? = null
        for ((index, url) in urls.withIndex()) {
            try {
                return acquire(url, request, expectedSha256, consume)
            } catch (error: OpdsChecksumMismatchException) {
                // R344/R493: Never silently fall back to another mirror after an explicit checksum/edition mismatch.
                throw error
            } catch (error: java.net.SocketTimeoutException) {
                if (request.isCancelled() || index == urls.lastIndex) throw error
                lastError = error
            } catch (error: InterruptedIOException) {
                throw error
            } catch (error: OpdsHttpException) {
                if (error.status == 401 || error.status == 403 ||
                    isOpdsStaleEditionAcquisitionError(origin, error) ||
                    index == urls.lastIndex
                ) throw error
                lastError = error
            } catch (error: IOException) {
                if (index == urls.lastIndex) throw error
                lastError = error
            }
        }
        throw lastError ?: IOException("EPUB acquisition failed")
    }

    fun <T> acquireEntry(
        entry: OpdsEntry,
        feedSourceUrl: URI? = origin,
        request: OpdsRequest = OpdsRequest(),
        consume: (InputStream) -> T,
    ): T = acquireAny(
        urls = entry.allEpubLinks,
        request = request,
        expectedSha256 = entry.selectedHolosEditionDigest(origin, feedSourceUrl),
        consume = consume,
    )

    fun <T> document(
        url: URI,
        accept: String,
        request: OpdsRequest,
        etag: String? = null,
        lastModified: String? = null,
        maxBytes: Long = 2L * 1024 * 1024,
        consume: (InputStream, URI, WebDocument) -> T,
    ): T = get(url, accept, maxBytes, 45, request, etag, lastModified, consume)

    fun fetchImageBytes(
        url: URI,
        request: OpdsRequest = OpdsRequest(),
        maxBytes: Long = 8L * 1024 * 1024,
    ): ByteArray = get(
        url,
        "image/webp, image/jpeg, image/png, image/*;q=0.8",
        maxBytes,
        20,
        request,
    ) { input, _, _ -> input.readBytes() }

    private fun <T> get(
        start: URI,
        accept: String,
        maxBytes: Long,
        maxSeconds: Long,
        request: OpdsRequest,
        etag: String? = null,
        lastModified: String? = null,
        consume: (InputStream, URI, WebDocument) -> T,
    ): T {
        var url = requireWebUri(start, allowLoopbackHttp)
        val deadline = System.nanoTime() + maxSeconds * 1_000_000_000L
        repeat(6) {
            request.check(deadline)
            val connection = connect(url)
            try {
                request.attach(connection, deadline)
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (auth != null && sameOrigin(source, url)) connection.setRequestProperty("Authorization", auth)
                val conditional = url == start && (etag != null || lastModified != null)
                if (conditional) {
                    etag?.let { connection.setRequestProperty("If-None-Match", it) }
                    lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
                }
                val status = connection.responseCode
                request.check(deadline)
                if (status in listOf(301, 302, 303, 307, 308)) {
                    url = connection.getHeaderField("Location")?.let { resolveWebUri(url, it, allowLoopbackHttp) }
                        ?: throw IOException("Unsafe or missing OPDS redirect")
                } else {
                    val rawSha = connection.getHeaderField("X-Holos-Content-SHA256")?.trim()?.lowercase(java.util.Locale.ROOT)
                    val validSha = rawSha?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                    val response = WebDocument(
                        connection.contentType?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT),
                        status, connection.getHeaderField("ETag").safeValidator(),
                        connection.getHeaderField("Last-Modified").safeValidator(),
                        validSha,
                    )
                    if (status == 304 && conditional) return consume(java.io.ByteArrayInputStream(byteArrayOf()), url, response)
                    if (status != 200) {
                        val errorBody = if ((status == 401 && response.contentType == OpdsAuthDocument.MIME) || status == 410) {
                            runCatching {
                                connection.errorStream?.use { err ->
                                    BoundedInput(err, 64L * 1024, deadline, request).readBytes().toString(Charsets.UTF_8)
                                }
                            }.getOrNull()
                        } else null
                        if (request.isCancelled()) request.check(deadline)
                        val authDoc = if (status == 401 && response.contentType == OpdsAuthDocument.MIME && errorBody != null) {
                            runCatching { OpdsAuthDocument.parse(errorBody) }.getOrNull()
                        } else null
                        val errorCode = if (status == 410) extractOpdsErrorCode(errorBody) else null
                        val retryAfter = if (status == 429 || status == 503) {
                            parseRetryAfterMillis(connection.getHeaderField("Retry-After"))
                        } else null
                        throw OpdsHttpException(status, authDoc, retryAfter, url, errorCode)
                    }
                    val expectedLength = connection.contentLengthLong
                    if (expectedLength > maxBytes) throw OpdsLimitException()
                    connection.inputStream.use {
                        return consume(BoundedInput(it, maxBytes, deadline, request, expectedLength), url,
                            if (url == start) response else response.copy(etag = null, lastModified = null))
                    }
                }
            } finally {
                request.detach(connection)
                connection.disconnect()
            }
        }
        throw IOException("Too many OPDS redirects")
    }

    private class BoundedInput(
        input: InputStream,
        private val maxBytes: Long,
        private val deadline: Long,
        private val request: OpdsRequest,
        private val expectedLength: Long = -1L,
    ) : FilterInputStream(input) {
        private var total = 0L

        override fun read(): Int {
            request.check(deadline)
            val value = `in`.read()
            if (value != -1) count(1) else verifyComplete()
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            request.check(deadline)
            val size = `in`.read(bytes, offset, length)
            if (size > 0) count(size.toLong()) else if (size == -1) verifyComplete()
            return size
        }

        private fun verifyComplete() {
            if (expectedLength >= 0L && total < expectedLength) {
                throw java.io.EOFException("Truncated OPDS response ($total of $expectedLength bytes)")
            }
        }

        override fun skip(n: Long): Long {
            request.check(deadline)
            return `in`.skip(n).also(::count)
        }

        private fun count(size: Long) {
            total += size
            if (total > maxBytes) throw OpdsLimitException()
            request.check(deadline)
        }
    }
}

internal fun isSameOrigin(a: URI, b: URI): Boolean = sameOrigin(a, b)

private fun sameOrigin(a: URI, b: URI) =
    a.scheme.equals(b.scheme, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && effectivePort(a) == effectivePort(b)

private fun effectivePort(uri: URI): Int = when {
    uri.port != -1 -> uri.port
    uri.scheme.equals("http", ignoreCase = true) -> 80
    else -> 443
}

private fun String?.safeValidator(): String? = this?.takeIf { value ->
    value.length in 1..512 && value.all { it in ' '..'~' }
}
