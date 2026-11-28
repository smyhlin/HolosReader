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

    fun discover(): ReaderCapabilities =
        getCapabilities { readCapabilities(it.readLimited(64 * 1024)) }

    private fun <T> getCapabilities(read: (InputStream) -> T): T {
        try {
            val connection = connect(origin.uri.resolve("/v1/capabilities"))
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.useCaches = false
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Accept-Encoding", "identity")
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                when (connection.responseCode) {
                    200 -> Unit
                    in 300..399 -> throw ReaderApiException(ReaderApiProblem.REDIRECT)
                    401, 403 -> throw ReaderApiException(ReaderApiProblem.AUTHENTICATION)
                    404, 405 -> throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
                    503 -> throw ReaderApiException(ReaderApiProblem.BUSY)
                    else -> throw ReaderApiException(ReaderApiProblem.SERVER)
                }
                if (connection.contentLengthLong > 64 * 1024 ||
                    connection.getHeaderField("Content-Type")?.substringBefore(';')?.trim() != "application/json"
                ) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
                return connection.inputStream.use(read)
            } finally {
                connection.disconnect()
            }
        } catch (error: ReaderApiException) {
            throw error
        } catch (error: InterruptedIOException) {
            if (Thread.currentThread().isInterrupted) throw error
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        } catch (_: SSLException) {
            throw ReaderApiException(ReaderApiProblem.TLS)
        } catch (_: IOException) {
            throw ReaderApiException(ReaderApiProblem.NETWORK)
        }
    }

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
