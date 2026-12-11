package com.holos.reader.ui

import android.content.Context
import android.util.Base64
import com.holos.reader.remote.READER_PREPARED_TEXT_MODE
import com.holos.reader.remote.ReaderOrigin
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Enough of the Reader HTTPS API to count real enrollment PUTs on an isolated emulator. */
internal class LoopbackPrivateVoiceEndpoint(testContext: Context) : AutoCloseable {
    companion object {
        private const val HOST = "127.0.0.1"
        private val voice = """"voice":"holos-uk","recipe":"fixture-v1","backend":"ort-cpu","sampleRate":24000,"channels":1,"format":"pcm_s16le","textModes":["$READER_PREPARED_TEXT_MODE"]"""
        private val caps = """
            {"apiVersion":1,"maxTextCodePoints":2000,"live":{$voice},
             "offline":{$voice,"cacheVersion":2,"pauseMs":260,"maxRequestBytes":1048576,"maxChapters":32,"maxBlocksPerChapter":256,"maxSegmentsPerBlock":8},
             "adaptiveVoices":{"version":1,"live":[{"model":"holos-tts",$voice}],"offline":[{"model":"holos-tts",$voice}],"offlineRecipe":"fixture-adaptive-v1"},
             "voiceEnrollment":{"version":1,"ownerScope":"deployment-owner-v1","mediaType":"audio/wav","encoding":"pcm_s16le","channels":1,
               "maxBytes":65536,"minSeconds":1,"maxSeconds":15,"minSampleRate":8000,"maxSampleRate":48000,"operations":["enroll","list","delete"]}}
        """.trimIndent().toByteArray()
        private val enrollment = """{"id":"holos-private-${"4".repeat(32)}","model":"holos-tts"}""".toByteArray()
    }

    val token = "private-voice-regression-token"
    val putCount = AtomicInteger()
    val uploads = ConcurrentLinkedQueue<ByteArray>()
    private val failure = AtomicReference<Throwable>()
    private val previousFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val server: java.net.ServerSocket
    val origin: ReaderOrigin
    private val thread: Thread

    init {
        // Use a software server key and an IP SAN so platform TLS can verify the loopback origin normally.
        // The Android test APK alone contains this key, and the fixture CA's signing key is not retained.
        val password = "loopback-test".toCharArray()
        val encoded = testContext.assets.open("private-voice-loopback-fixture.txt").bufferedReader().use {
            Base64.decode(it.readText(), Base64.DEFAULT)
        }
        val keys = KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(encoded), password) }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val serverTls = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("fixture-ca", keys.getCertificateChain("loopback").last())
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        server = serverTls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName(HOST))
        origin = ReaderOrigin.parse("https://$HOST:${server.localPort}")
        HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.socketFactory)
        thread = Thread({
            try {
                while (!server.isClosed) server.accept().use(::reply)
            } catch (t: Throwable) {
                if (t !is SocketException || !server.isClosed) failure.set(t)
            }
        }, "PrivateVoiceHttpsFixture").apply { isDaemon = true; start() }
    }

    private fun reply(socket: Socket) {
        socket.soTimeout = 5_000
        val input = BufferedInputStream(socket.getInputStream())
        val method = input.line()
        val put = method.startsWith("PUT /v1/voice-enrollments/")
        if (put) putCount.incrementAndGet()
        var length = 0
        var authorized = false
        while (true) {
            val header = input.line()
            if (header.isEmpty()) break
            when {
                header.startsWith("Content-Length:", ignoreCase = true) -> length = header.substringAfter(':').trim().toInt()
                header.startsWith("Authorization:", ignoreCase = true) -> authorized = header.substringAfter(':').trim() == "Bearer $token"
            }
        }
        check(authorized) { "Missing test endpoint authorization" }
        val body = if (put) {
            check(length in 44..65536)
            uploads += ByteArray(length).also { DataInputStream(input).readFully(it) }
            enrollment
        } else {
            check(method.startsWith("GET /v1/capabilities ")) { "Unexpected fixture request: $method" }
            caps
        }
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(body)
            flush()
        }
    }

    private fun BufferedInputStream.line(): String = buildString {
        while (true) {
            val b = read()
            check(b >= 0 && length < 4096) { "Incomplete HTTP fixture request" }
            if (b == '\n'.code) break
            if (b != '\r'.code) append(b.toChar())
        }
    }

    override fun close() {
        try {
            server.close()
            thread.join(6_000)
            check(!thread.isAlive) { "HTTPS fixture did not stop" }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previousFactory)
        }
        failure.get()?.let { throw it }
    }
}
