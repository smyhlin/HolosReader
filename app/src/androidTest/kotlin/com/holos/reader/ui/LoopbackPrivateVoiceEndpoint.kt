package com.holos.reader.ui

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.holos.reader.remote.READER_PREPARED_TEXT_MODE
import com.holos.reader.remote.ReaderOrigin
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** Enough of the Reader HTTPS API to count real enrollment PUTs on an isolated emulator. */
internal class LoopbackPrivateVoiceEndpoint : AutoCloseable {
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
    private val alias = "private-voice-${UUID.randomUUID()}"
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val previousFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val previousVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
    private val server: java.net.ServerSocket
    val origin: ReaderOrigin
    private val thread: Thread

    init {
        val privateKey = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setCertificateSubject(X500Principal("CN=Private Voice Regression"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                .build())
        }.generateKeyPair().private
        val certificate = keys.getCertificate(alias) as X509Certificate
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == "RSA") arrayOf(alias) else null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                getServerAliases(keyType, issuers)?.first()
            override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(certificate)
            override fun getPrivateKey(alias: String?): PrivateKey = privateKey
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        val serverTls = SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(keyManager), null, null) }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry(alias, certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        server = serverTls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName(HOST))
        origin = ReaderOrigin.parse("https://$HOST:${server.localPort}")
        HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.socketFactory)
        HttpsURLConnection.setDefaultHostnameVerifier { host, session ->
            if (host == HOST) session.peerCertificates.firstOrNull() == certificate
            else previousVerifier.verify(host, session)
        }
        thread = Thread({
            try {
                while (!server.isClosed) server.accept().use(::reply)
            } catch (t: Throwable) {
                if (!server.isClosed) failure.set(t)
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
            HttpsURLConnection.setDefaultHostnameVerifier(previousVerifier)
            keys.deleteEntry(alias)
        }
        failure.get()?.let { throw it }
    }
}
