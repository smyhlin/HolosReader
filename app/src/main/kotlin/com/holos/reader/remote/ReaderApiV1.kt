package com.holos.reader.remote

import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.math.BigDecimal
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal class ReaderOrigin private constructor(val uri: URI) {
    val address: String get() = uri.toASCIIString()

    companion object {
        fun parse(text: String): ReaderOrigin {
            val url = runCatching { URI(text.trim()) }.getOrNull()
            require(url != null && url.scheme.equals("https", ignoreCase = true) && url.host != null &&
                url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
                (url.rawPath.isEmpty() || url.rawPath == "/") && (url.port == -1 || url.port in 1..65535)
            ) { "Expected a trusted HTTPS origin" }
            return ReaderOrigin(URI("https", null, url.host.lowercase(Locale.ROOT), url.port.takeUnless { it == 443 } ?: -1, null, null, null))
        }
    }
}

internal data class ReaderVoice(
    val voice: String,
    val recipe: String,
    val backend: String,
    val sampleRate: Int,
)

internal data class ReaderOfflineVoice(
    val voice: ReaderVoice,
    val cacheVersion: Int,
    val pauseMs: Int,
    val maxRequestBytes: Int,
    val maxChapters: Int,
    val maxBlocksPerChapter: Int,
    val maxSegmentsPerBlock: Int,
)

internal data class ReaderCapabilities(
    val maxTextCodePoints: Int,
    val live: ReaderVoice,
    val offline: ReaderOfflineVoice?,
)

internal enum class ReaderApiProblem { AUTHENTICATION, TLS, INCOMPATIBLE, REDIRECT, BUSY, SERVER, NETWORK }

internal class ReaderApiException(val problem: ReaderApiProblem) : IOException(problem.name)

internal class ReaderApiV1(
    private val origin: ReaderOrigin,
    private val token: String?,
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    init {
        require(token == null || token.isNotEmpty() && token.length <= 2048 && token.all { it in '!'..'~' }) {
            "Invalid bearer token"
        }
    }

    fun discover(cancel: ReaderRequestCancellation = ReaderRequestCancellation()): ReaderCapabilities =
        request("/v1/capabilities", "application/json", null, cancel) { connection, input ->
            if (connection.contentLengthLong > 64 * 1024 || !connection.hasMime("application/json")) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
            readCapabilities(input.readLimited(64 * 1024))
        }

    fun stream(
        capabilities: ReaderCapabilities,
        text: String,
        speed: Float,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
        onPcm: (FloatArray) -> Unit,
    ) {
        val voice = capabilities.live
        require(text.isNotBlank() && text.codePointCount(0, text.length) <= capabilities.maxTextCodePoints)
        require(speed in 0.5f..2.5f)
        val body = """{"text":${quote(text)},"voice":${quote(voice.voice)},"speed":$speed}""".toByteArray(Charsets.UTF_8)
        require(body.size <= 16_384)
        request("/v1/synthesize", "audio/pcm", body, cancel, maySendText) { connection, input ->
            if (!connection.hasMime("audio/pcm") ||
                connection.getHeaderField("X-Holos-Audio-Format") != "pcm_s16le" ||
                connection.getHeaderField("X-Holos-Sample-Rate")?.toIntOrNull() != voice.sampleRate ||
                connection.getHeaderField("X-Holos-Channels") != "1" ||
                connection.getHeaderField("X-Holos-Recipe") != voice.recipe
            ) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            var trailing = 0
            var frames = 0L
            val buffer = ByteArray(8192)
            while (true) {
                cancel.check()
                val count = input.read(buffer, trailing, buffer.size - trailing)
                cancel.check()
                if (count < 0) break
                val end = count + trailing
                val complete = end / 2
                if (complete > 0) {
                    frames += complete
                    val pcm = FloatArray(complete) { i ->
                        val lo = buffer[i * 2].toInt() and 0xff
                        val hi = buffer[i * 2 + 1].toInt()
                        ((hi shl 8) or lo) / 32768f
                    }
                    onPcm(pcm)
                }
                trailing = end % 2
                if (trailing != 0) buffer[0] = buffer[end - 1]
            }
            val bytes = connection.contentLengthLong
            if (trailing != 0 || frames == 0L || bytes >= 0 && frames * 2 != bytes) {
                throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            }
        }
    }

    private fun <T> request(
        path: String,
        accept: String,
        body: ByteArray?,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean = { false },
        read: (HttpsURLConnection, InputStream) -> T,
    ): T {
        try {
            cancel.check()
            check(body == null || maySendText()) { "Remote narration consent is required" }
            val connection = connect(origin.uri.resolve(path))
            try {
                cancel.attach(connection)
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = if (body == null) 8_000 else 130_000
                connection.useCaches = false
                connection.requestMethod = if (body == null) "GET" else "POST"
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Encoding", "identity")
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                cancel.check()
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use {
                        cancel.check()
                        check(maySendText()) { "Remote narration consent is required" }
                        it.write(body)
                    }
                }
                when (connection.responseCode) {
                    200 -> Unit
                    in 300..399 -> throw ReaderApiException(ReaderApiProblem.REDIRECT)
                    401, 403 -> throw ReaderApiException(ReaderApiProblem.AUTHENTICATION)
                    404, 405 -> throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
                    503 -> throw ReaderApiException(ReaderApiProblem.BUSY)
                    else -> throw ReaderApiException(ReaderApiProblem.SERVER)
                }
                cancel.check()
                return connection.inputStream.use { read(connection, it) }
            } finally {
                if (cancel.detach(connection)) connection.disconnect()
            }
        } catch (error: ReaderApiException) {
            throw error
        } catch (error: InterruptedIOException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        } catch (_: SSLException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.TLS)
        } catch (_: IOException) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        }
    }

    private fun HttpsURLConnection.hasMime(type: String): Boolean =
        getHeaderField("Content-Type")?.substringBefore(';')?.trim().equals(type, ignoreCase = true)

    private fun readCapabilities(bytes: ByteArray): ReaderCapabilities {
        try {
            val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            val data = BoundedJson(utf8.decode(ByteBuffer.wrap(bytes)).toString()).read()
            require(data.int("apiVersion", 1..1) == 1)
            val offline = if (data["offline"] == null) {
                require(data.containsKey("offline"))
                null
            } else {
                val descriptor = data.obj("offline")
                ReaderOfflineVoice(
                    descriptor.voice(), descriptor.int("cacheVersion", 2..2), descriptor.int("pauseMs", 260..260),
                    descriptor.int("maxRequestBytes", 1..2 * 1024 * 1024), descriptor.int("maxChapters", 1..256),
                    descriptor.int("maxBlocksPerChapter", 1..1024), descriptor.int("maxSegmentsPerBlock", 1..16),
                )
            }
            return ReaderCapabilities(data.int("maxTextCodePoints", 1..2000), data.obj("live").voice(), offline)
        } catch (_: IllegalArgumentException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        } catch (_: ArithmeticException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
        }
    }

    private fun Map<*, *>.voice(): ReaderVoice {
        require(int("channels", 1..1) == 1 && text("format") == "pcm_s16le")
        return ReaderVoice(text("voice"), text("recipe"), text("backend"), int("sampleRate", 8_000..96_000))
    }

    private fun Map<*, *>.obj(key: String): Map<*, *> =
        this[key] as? Map<*, *> ?: throw IllegalArgumentException()

    private fun Map<*, *>.int(key: String, range: IntRange): Int =
        ((this[key] as? BigDecimal)?.intValueExact() ?: throw IllegalArgumentException()).also { require(it in range) }

    private fun Map<*, *>.text(key: String): String =
        (this[key] as? String ?: throw IllegalArgumentException()).also {
            require(it.length in 1..256 && it.all { char -> char in '!'..'~' })
        }

    private fun quote(text: String): String = buildString {
        append('"')
        for (char in text) when (char) {
            '"', '\\' -> append('\\').append(char)
            in '\u0000'..'\u001f' -> append("\\u").append(char.code.toString(16).padStart(4, '0'))
            else -> append(char)
        }
        append('"')
    }

    private fun InputStream.readLimited(maxBytes: Int): ByteArray {
        val deadline = System.nanoTime() + 12_000_000_000L
        val buffer = ByteArray(4096)
        val out = ByteArrayOutputStream()
        while (true) {
            if (Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0) throw InterruptedIOException()
            val size = read(buffer)
            if (size < 0) return out.toByteArray()
            if (out.size() + size > maxBytes) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
            out.write(buffer, 0, size)
        }
    }
}

internal class ReaderRequestCancellation(private val ended: () -> Boolean = { false }) {
    private val active = AtomicReference<HttpsURLConnection?>()

    fun check() {
        if (ended() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    fun attach(connection: HttpsURLConnection) {
        check(active.compareAndSet(null, connection))
        check()
    }

    fun detach(connection: HttpsURLConnection): Boolean = active.compareAndSet(connection, null)

    /** Stop/seek may run on the UI thread, so transport teardown runs off it. */
    fun disconnect() {
        val connection = active.getAndSet(null) ?: return
        Thread({ runCatching { connection.disconnect() } }, "ReaderRemoteDisconnect").apply {
            isDaemon = true
            start()
        }
    }
}
