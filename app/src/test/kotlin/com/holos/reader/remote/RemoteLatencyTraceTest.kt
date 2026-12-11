package com.holos.reader.remote

import android.content.SharedPreferences
import com.holos.reader.tts.TtsDiagnostics
import com.holos.reader.tts.TtsTraceStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/**
 * Verifies single-trace-ID propagation (`X-Holos-Trace-Id`) and monotonic latency stage boundaries
 * (`REQUEST_START` -> `HEADERS_RECEIVED` -> `FIRST_PCM_FRAME`) for HolosReader #229.
 */
class RemoteLatencyTraceTest {

    private val caps = ReaderCapabilities(
        live = ReaderVoice(
            voice = "holos-uk",
            recipe = "holos-fp32-speaker84-r4",
            backend = "cpu",
            sampleRate = 24_000,
            acceptsPreparedText = true,
        ),
        offline = null,
        maxTextCodePoints = 500,
    )

    private class LoopbackHttpsProxyConnection(
        url: URL,
        private val delegate: HttpURLConnection,
    ) : HttpsURLConnection(url) {
        override fun getRequestMethod(): String = delegate.requestMethod
        override fun setRequestMethod(method: String?) { delegate.requestMethod = method }
        override fun getInstanceFollowRedirects(): Boolean = delegate.instanceFollowRedirects
        override fun setInstanceFollowRedirects(followRedirects: Boolean) { delegate.instanceFollowRedirects = followRedirects }
        override fun setConnectTimeout(timeout: Int) { delegate.connectTimeout = timeout }
        override fun setReadTimeout(timeout: Int) { delegate.readTimeout = timeout }
        override fun setUseCaches(usecaches: Boolean) { delegate.useCaches = usecaches }
        override fun setDoOutput(dooutput: Boolean) { delegate.doOutput = dooutput }
        override fun setFixedLengthStreamingMode(contentLength: Int) { delegate.setFixedLengthStreamingMode(contentLength) }
        override fun setRequestProperty(key: String?, value: String?) { delegate.setRequestProperty(key, value) }
        override fun getRequestProperty(key: String?): String? = delegate.getRequestProperty(key)
        override fun getOutputStream(): OutputStream = delegate.outputStream
        override fun getInputStream(): InputStream = delegate.inputStream
        override fun getErrorStream(): InputStream? = delegate.errorStream
        override fun getResponseCode(): Int = delegate.responseCode
        override fun getHeaderField(name: String?): String? = delegate.getHeaderField(name)
        override fun getContentLengthLong(): Long = delegate.contentLengthLong
        override fun connect() = delegate.connect()
        override fun disconnect() = delegate.disconnect()
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    @Test
    fun sanitizesTraceIdAndRejectsHeaderInjectionOrUnsafeCharacters() {
        assertEquals("hr-0123456789abcdef", sanitizeTraceId("hr-0123456789abcdef"))
        assertEquals("trace_A-9", sanitizeTraceId("  trace_A-9  "))
        assertNull(sanitizeTraceId(null))
        assertNull(sanitizeTraceId(""))
        assertNull(sanitizeTraceId("   "))
        assertNull(sanitizeTraceId("bad\r\nX-Injected: 1"))
        assertNull(sanitizeTraceId("bad value with spaces"))
        assertNull(sanitizeTraceId("a".repeat(65)))
    }

    @Test
    fun propagatesSingleTraceIdAndEmitsOrderedLatencyStageBoundariesOverHttp() {
        val traceId = "hr-d16a1b2c3d4e5f60"
        val receivedTraceHeader = AtomicReference<String?>()
        val server = ServerSocket(0)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = exec.submit {
                server.accept().use { socket ->
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val key = line.substring(0, colon).trim()
                            val value = line.substring(colon + 1).trim()
                            if (key.equals(HEADER_HOLOS_TRACE_ID, ignoreCase = true)) {
                                receivedTraceHeader.set(value)
                            } else if (key.equals("Content-Length", ignoreCase = true)) {
                                contentLength = value.toIntOrNull() ?: 0
                            }
                        }
                    }
                    if (contentLength > 0) {
                        val sink = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = reader.read(sink, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                    }
                    val pcmBytes = ByteArray(960) // 480 PCM16 frames = 20 ms @ 24 kHz
                    val out = ByteArrayOutputStream()
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: audio/pcm\r\n")
                        append("Content-Length: ${pcmBytes.size}\r\n")
                        append("X-Holos-Text-Mode: $READER_PREPARED_TEXT_MODE\r\n")
                        append("X-Holos-Audio-Format: pcm_s16le\r\n")
                        append("X-Holos-Sample-Rate: 24000\r\n")
                        append("X-Holos-Channels: 1\r\n")
                        append("X-Holos-Recipe: holos-fp32-speaker84-r4\r\n")
                        append("$HEADER_HOLOS_TRACE_ID: $traceId\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.ISO_8859_1))
                    out.write(pcmBytes)
                    socket.getOutputStream().write(out.toByteArray())
                    socket.getOutputStream().flush()
                }
            }

            val origin = ReaderOrigin.parse("https://reader.example.invalid")
            val api = ReaderApiV1(
                origin = origin,
                token = "secret-bearer-token",
                connect = { uri ->
                    val realUrl = URL("http://127.0.0.1:${server.localPort}${uri.rawPath}")
                    LoopbackHttpsProxyConnection(uri.toURL(), realUrl.openConnection() as HttpURLConnection)
                },
            )
            val events = CopyOnWriteArrayList<RemoteStreamTraceEvent>()
            var totalFrames = 0
            val ok = api.streamBlock(
                capabilities = caps,
                text = "Привіт, світе! Перевірка кореляції трасування.",
                speed = 1.0f,
                cancel = ReaderRequestCancellation(),
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                traceId = traceId,
                onStreamTrace = { events.add(it) },
                onPcm = { totalFrames += it.size },
            )
            serverFuture.get(5, TimeUnit.SECONDS)

            assertTrue(ok)
            assertEquals(480, totalFrames)
            assertEquals(traceId, receivedTraceHeader.get())
            assertEquals(
                listOf(
                    RemoteStreamTraceEvent.Stage.REQUEST_START,
                    RemoteStreamTraceEvent.Stage.HEADERS_RECEIVED,
                    RemoteStreamTraceEvent.Stage.FIRST_PCM_FRAME,
                ),
                events.map { it.stage },
            )
            assertTrue(events.all { it.traceId == traceId })
            assertEquals(200, events[1].httpStatus)
            assertEquals(traceId, events[1].serverEchoedTraceId)
            assertEquals(480, events[2].firstPcmFrames)
            assertTrue("FIRST_PCM_FRAME must be >= HEADERS_RECEIVED", events[2].reqElapsedUs >= events[1].reqElapsedUs)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun cancellationBeforeRequestPreventsRemoteTraceEmission() {
        val cancel = ReaderRequestCancellation { true }
        val events = CopyOnWriteArrayList<RemoteStreamTraceEvent>()
        val api = ReaderApiV1(ReaderOrigin.parse("https://reader.example.invalid"), null) {
            error("Must not connect when cancelled")
        }
        assertThrows(java.io.InterruptedIOException::class.java) {
            api.streamBlock(
                capabilities = caps,
                text = "Скасований запит.",
                speed = 1.0f,
                cancel = cancel,
                stressify = { it },
                awaitPlayback = { true },
                maySendText = { true },
                traceId = "hr-cancelled123456",
                onStreamTrace = { events.add(it) },
                onPcm = {},
            )
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun briefHeadAdvanceThenStallFailsSustainedThresholdWhilePreservingFirstHeadTimestamp() {
        val tracker = RemoteLatencyTraceHarness.PlaybackHeadTracker(sampleRateHz = 24_000)
        assertEquals(24_000L, tracker.requiredFrames)

        assertFalse(tracker.recordSample(playedFrames = 0L, elapsedSinceStartMs = 40L))
        assertEquals(-1L, tracker.firstPositiveHeadMs)

        // Brief advance (50 ms at 24 kHz) followed by a stall must NOT satisfy sustained threshold.
        assertFalse(tracker.recordSample(playedFrames = 1_200L, elapsedSinceStartMs = 125L))
        assertFalse(tracker.recordSample(playedFrames = 1_200L, elapsedSinceStartMs = 500L))
        assertFalse(tracker.recordSample(playedFrames = 1_200L, elapsedSinceStartMs = 2_000L))

        assertEquals(125L, tracker.firstPositiveHeadMs)
        assertEquals(1_200L, tracker.firstPositiveHeadFrames)
        assertEquals(1_200L, tracker.maxPlayedFrames)
        assertEquals(50L, tracker.maxPlayedDurationMs)
        assertEquals(-1L, tracker.sustainedReachedMs)
        assertFalse(tracker.sustainedMet)

        val err = assertThrows(IllegalStateException::class.java) {
            tracker.requireSustained()
        }
        assertTrue(err.message.orEmpty().contains("requiredFrames=24000"))
        assertTrue(err.message.orEmpty().contains("firstPositiveHeadMs=125"))
    }

    @Test
    fun sustainedThresholdScalesWithNegotiatedSampleRate() {
        val tracker48k = RemoteLatencyTraceHarness.PlaybackHeadTracker(sampleRateHz = 48_000)
        assertEquals(48_000L, tracker48k.requiredFrames)

        // 24,000 frames at 48 kHz is only 500 ms — must fail the 1000 ms sustained threshold.
        assertFalse(tracker48k.recordSample(playedFrames = 24_000L, elapsedSinceStartMs = 600L))
        assertEquals(500L, tracker48k.maxPlayedDurationMs)
        assertFalse(tracker48k.sustainedMet)

        // Once playback head reaches >= 48,000 frames (1000 ms at 48 kHz), sustained check passes.
        assertTrue(tracker48k.recordSample(playedFrames = 48_000L, elapsedSinceStartMs = 1_150L))
        assertEquals(600L, tracker48k.firstPositiveHeadMs)
        assertEquals(1_150L, tracker48k.sustainedReachedMs)
        assertEquals(1_000L, tracker48k.maxPlayedDurationMs)
        tracker48k.requireSustained()
    }

    @Test
    fun stageSummaryTracksServerTraceIdAndDistinguishesHeaderPcmWriteAndPlaybackHeadStages() {
        val summary = RemoteLatencyTraceHarness.LatencyTraceStageSummary()
        val tid = "hr-0123456789abcdef"

        summary.record(TtsDiagnostics.TraceEvent(tid, TtsTraceStage.REMOTE_REQUEST, "remote_request", 0, 10_000L, 0L, 24_000L, 0L))
        summary.record(TtsDiagnostics.TraceEvent(tid, TtsTraceStage.REMOTE_HEADERS, "remote_headers", 0, 85_000L, 75_000L, 200L, 24_000L))
        summary.record(TtsDiagnostics.TraceEvent(tid, TtsTraceStage.REMOTE_FIRST_PCM, "remote_first_pcm", 0, 120_000L, 110_000L, 480L, 24_000L))
        summary.record(TtsDiagnostics.TraceEvent(tid, TtsTraceStage.FIRST_WRITE, "first_write", 0, 145_000L, 4_800L, 24_000L, 0L))
        summary.record(TtsDiagnostics.TraceEvent(tid, TtsTraceStage.FIRST_AUDIO_FRAME, "first_audio_frame", 0, 210_000L, 960L, 24_000L, 0L))

        summary.requireObservedStages()
        assertEquals(tid, summary.traceId)
        assertEquals(24_000, summary.negotiatedSampleRateHz)
        assertEquals(85_000L, summary.remoteHeadersUs)
        assertEquals(120_000L, summary.remoteFirstPcmUs)
        assertEquals(145_000L, summary.firstWriteUs)
        assertEquals(210_000L, summary.firstAudioFrameHeadUs)
        assertEquals(960L, summary.firstAudioFrameHeadFrames)
    }

    @Test
    fun scopedPrefsSnapshotRestoresTouchedKeysRemovesNewKeysAndPreservesUntouchedKeys() {
        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                "app_language" to "UK",
                "font_sp" to 19.0f, // untouched user preference
                "origin" to "https://preexisting.example.invalid:9443",
                "token" to "synthetic-preexisting-token",
                "sync_device_id" to "dev-keep-me", // untouched server preference
            ),
        )
        val keys = RemoteLatencyTraceHarness.HOLOS_READER_PREFS_KEYS + RemoteLatencyTraceHarness.READER_SERVER_PREFS_KEYS
        val snapshot = RemoteLatencyTraceHarness.ScopedPrefsSnapshot.capture(prefs, keys)

        // Simulate trace mutations: overwrite existing keys, introduce previously-absent keys, leave untouched keys alone.
        prefs.edit()
            .putString("app_language", "EN")
            .putFloat("speed", 1.0f)
            .putString("origin", "https://127.0.0.1:18902")
            .putString("token", "synthetic-trace-token")
            .putString("narration_origin", "https://127.0.0.1:18902")
            .putInt("verified_sample_rate", 24_000)
            .commit()

        assertTrue(snapshot.restore(prefs))

        // Restored original values
        assertEquals("UK", prefs.getString("app_language", null))
        assertEquals("https://preexisting.example.invalid:9443", prefs.getString("origin", null))
        assertEquals("synthetic-preexisting-token", prefs.getString("token", null))
        // Removed keys that did not exist before
        assertFalse(prefs.contains("speed"))
        assertFalse(prefs.contains("narration_origin"))
        assertFalse(prefs.contains("verified_sample_rate"))
        // Preserved untouched keys without blanket clear
        assertEquals(19.0f, prefs.getFloat("font_sp", 0f))
        assertEquals("dev-keep-me", prefs.getString("sync_device_id", null))
    }

    @Test
    fun fixtureIdentityGeneratesDistinctNonCollidingNoncesForSameTag() {
        val a = RemoteLatencyTraceHarness.buildFixtureIdentity("same tag/1")
        val b = RemoteLatencyTraceHarness.buildFixtureIdentity("same tag/1")
        assertNotEquals(a.nonce, b.nonce)
        assertNotEquals(a.fileName, b.fileName)
        assertNotEquals(a.identifierUrn, b.identifierUrn)
        assertTrue(a.fileName.startsWith("d16_latency_same_tag_1_"))
        assertTrue(a.fileName.endsWith(".epub"))
    }

    private class InMemorySharedPreferences(
        private val data: MutableMap<String, Any?> = LinkedHashMap(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removals.remove(key); updates[key] = values?.toSet() } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun remove(key: String?) = apply { if (key != null) { updates.remove(key); removals.add(key) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                for (k in removals) data.remove(k)
                for ((k, v) in updates) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
