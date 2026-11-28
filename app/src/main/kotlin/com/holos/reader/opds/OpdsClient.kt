package com.holos.reader.opds

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

internal class OpdsClient(
    private val source: URI,
    username: String = "",
    password: String = "",
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    init {
        requireHttps(source)
        require(':' !in username && (username.isNotBlank() || password.isEmpty())) { "Invalid OPDS username" }
    }

    private val auth = username.takeIf(String::isNotBlank)?.let {
        "Basic " + Base64.getEncoder().encodeToString("$it:$password".toByteArray(Charsets.UTF_8))
    }

    fun feed(url: URI): OpdsFeed = get(url, "application/atom+xml, application/xml, text/xml", 2L * 1024 * 1024, 45) { input, effective ->
        OpdsCatalog.feed(input, effective)
    }

    fun search(link: OpdsSearch, query: String): OpdsFeed {
        val url = when (link) {
            is OpdsSearch.Description -> get(
                link.url, "application/opensearchdescription+xml, application/xml, text/xml", 128L * 1024, 45,
            ) { input, effective -> OpdsCatalog.search(input, effective, query) }
            is OpdsSearch.Template -> OpdsCatalog.searchUrl(link.base, link.href, query)
                ?: throw IOException("Unsupported OPDS search URL")
        }
        return feed(url)
    }

    fun <T> acquire(url: URI, consume: (InputStream) -> T): T =
        get(url, "application/epub+zip, application/octet-stream", 512L * 1024 * 1024, 300) { input, _ -> consume(input) }

    private fun <T> get(
        start: URI,
        accept: String,
        maxBytes: Long,
        maxSeconds: Long,
        consume: (InputStream, URI) -> T,
    ): T {
        var url = requireHttps(start)
        val deadline = System.nanoTime() + maxSeconds * 1_000_000_000L
        repeat(6) {
            checkTime(deadline)
            val connection = connect(url)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (auth != null && sameOrigin(source, url)) connection.setRequestProperty("Authorization", auth)
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    url = connection.getHeaderField("Location")?.let { resolveHttps(url, it) }
                        ?: throw IOException("Unsafe or missing OPDS redirect")
                } else {
                    if (status == 401 || status == 403) throw IOException("Catalog sign-in failed (HTTPS Basic required)")
                    if (status != 200) throw IOException("Catalog HTTP status $status")
                    if (connection.contentLengthLong > maxBytes) throw IOException("OPDS response exceeds size limit")
                    connection.inputStream.use { return consume(BoundedInput(it, maxBytes, deadline), url) }
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many OPDS redirects")
    }

    private class BoundedInput(input: InputStream, private val maxBytes: Long, private val deadline: Long) : FilterInputStream(input) {
        private var total = 0L

        override fun read(): Int {
            checkTime(deadline)
            val value = super.read()
            if (value != -1) count(1)
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            checkTime(deadline)
            val size = super.read(bytes, offset, length)
            if (size > 0) count(size.toLong())
            return size
        }

        override fun skip(n: Long): Long {
            checkTime(deadline)
            return super.skip(n).also(::count)
        }

        private fun count(size: Long) {
            total += size
            if (total > maxBytes) throw IOException("OPDS response exceeds size limit")
        }
    }
}

private fun sameOrigin(a: URI, b: URI) =
    a.host.equals(b.host, ignoreCase = true) && httpsPort(a) == httpsPort(b)

private fun httpsPort(uri: URI): Int = if (uri.port == -1) 443 else uri.port

private fun checkTime(deadline: Long) {
    if (Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0) {
        throw java.io.InterruptedIOException("OPDS request cancelled or timed out")
    }
}
