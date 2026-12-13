package com.holos.reader.dictionary

import com.holos.reader.ui.DictionaryLookupGuard
import com.holos.reader.util.BoundedJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * JVM unit tests for D09: Opt-in Server Dictionary & Translation client integration
 * (HolosReaderServer #28 + Reader client contract).
 */
class ServerDictionaryIntegrationTest {

    private fun loadBundledEngine(): LocalDictionaryEngine {
        val assetsDir = File("src/main/assets/dictionaries")
        val ukEn = File(assetsDir, "holos_uk_en_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        val enUk = File(assetsDir, "holos_en_uk_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        return LocalDictionaryEngine(listOf(ukEn, enUk))
    }

    private data class RecordedHttpRequest(
        val method: String,
        val path: String,
        val authHeader: String?,
        val body: String,
    )

    private class MiniDictionaryServer(
        private val capabilitiesProvider: () -> Pair<Int, String>,
        private val lookupHandler: (RecordedHttpRequest) -> Pair<Int, String>,
        private val delayMs: Long = 0L,
    ) : AutoCloseable {
        val serverSocket = ServerSocket(0)
        val port: Int get() = serverSocket.localPort
        val origin: String get() = "http://127.0.0.1:$port"
        val requests = CopyOnWriteArrayList<RecordedHttpRequest>()
        private val running = AtomicBoolean(true)
        private val thread = Thread {
            while (running.get()) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    sock.use { s ->
                        val input = BufferedInputStream(s.getInputStream())
                        val headerBytes = ArrayList<Byte>()
                        var prev3 = 0
                        var prev2 = 0
                        var prev1 = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) return@use
                            headerBytes.add(b.toByte())
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                            prev3 = prev2
                            prev2 = prev1
                            prev1 = b
                        }
                        val headerText = String(headerBytes.toByteArray(), StandardCharsets.UTF_8)
                        val lines = headerText.split("\r\n")
                        val reqLine = lines.firstOrNull().orEmpty().split(" ")
                        val method = reqLine.getOrElse(0) { "GET" }
                        val path = reqLine.getOrElse(1) { "/" }
                        var contentLen = 0
                        var authHeader: String? = null
                        for (l in lines.drop(1)) {
                            val idx = l.indexOf(':')
                            if (idx > 0) {
                                val k = l.substring(0, idx).trim()
                                val v = l.substring(idx + 1).trim()
                                if (k.equals("Content-Length", ignoreCase = true)) contentLen = v.toIntOrNull() ?: 0
                                if (k.equals("Authorization", ignoreCase = true)) authHeader = v
                            }
                        }
                        val bodyBytes = ByteArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = input.read(bodyBytes, read, contentLen - read)
                            if (n <= 0) break
                            read += n
                        }
                        val body = String(bodyBytes, 0, read, StandardCharsets.UTF_8)
                        val rec = RecordedHttpRequest(method, path, authHeader, body)
                        requests.add(rec)

                        if (delayMs > 0) {
                            try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                        }
                        val (code, respBody) = when {
                            path == "/v1/capabilities" && method == "GET" -> capabilitiesProvider()
                            path == "/v1/dictionary/lookup" && method == "POST" -> lookupHandler(rec)
                            else -> 404 to """{"error":"not_found"}"""
                        }
                        val payload = respBody.toByteArray(StandardCharsets.UTF_8)
                        val statusText = when (code) {
                            200 -> "OK"
                            401 -> "Unauthorized"
                            404 -> "Not Found"
                            422 -> "Unprocessable Entity"
                            else -> "Error"
                        }
                        val respHeader = "HTTP/1.1 $code $statusText\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        runCatching {
                            s.getOutputStream().write(respHeader.toByteArray(StandardCharsets.UTF_8))
                            s.getOutputStream().write(payload)
                            s.getOutputStream().flush()
                        }
                    }
                }.start()
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            thread.join(1000)
        }
    }

    private fun standardCapsJson(sourceId: String = "holos-server-uk-en-cc0", sourceVersion: String = "sha256:v1"): String =
        """{
            "apiVersion": 1,
            "dictionary": {
                "version": 1,
                "endpoint": "/v1/dictionary/lookup",
                "modes": ["lookup", "translate"],
                "sourceId": "$sourceId",
                "sourceVersion": "$sourceVersion",
                "sources": [{"id": "$sourceId", "name": "Server Local UK-EN", "sourceLang": "uk", "targetLang": "en", "localOnly": true}],
                "languagePairs": [
                    {"source": "uk", "target": "en", "modes": ["lookup", "translate"]},
                    {"source": "uk", "target": "uk", "modes": ["lookup"]},
                    {"source": "en", "target": "uk", "modes": ["lookup", "translate"]}
                ],
                "externalTransfer": false,
                "privacyPolicy": "no_retention_local_only"
            }
        }"""

    @Test
    fun discoveryListsOnlyDirectionsForTheOperationAndDisclosesTheExactWireDirection() {
        val caps = """{
            "dictionary": {
                "modes": ["lookup", "translate"],
                "languagePairs": [
                    {"source": "de", "target": "uk", "modes": ["translate"]},
                    {"source": "uk", "target": "pl", "modes": ["lookup", "translate"]},
                    {"source": "uk", "target": "de", "modes": ["lookup", "translate"]},
                    {"source": "uk", "target": "uk", "modes": ["lookup"]},
                    {"source": "uk", "target": "en", "modes": ["lookup", "translate"]},
                    {"source": "en", "target": "uk", "modes": ["lookup", "translate"]}
                ]
            }
        }"""
        val replies = mapOf(
            Triple("Haus", "de", "uk") to "дім",
            Triple("книжка", "uk", "pl") to "książka",
            Triple("книжка", "uk", "de") to "Buch",
            Triple("книжка", "uk", "en") to "book",
            Triple("house", "en", "uk") to "будинок",
        )
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to caps },
            lookupHandler = { request ->
                val payload = BoundedJson(request.body).read()
                val text = payload["text"] as? String ?: ""
                val source = payload["source_lang"] as? String ?: ""
                val target = payload["target_lang"] as? String ?: ""
                val translation = replies[Triple(text, source, target)]
                if (translation == null) {
                    422 to """{"error":"unsupported_language_pair"}"""
                } else {
                    200 to """{"status":"found","entries":[{"headword":"$text","translation":"$translation"}]}"""
                }
            },
        ).use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val capability = checkNotNull(OptionalServerDictionaryClient.discoverCapability(cfg, AtomicBoolean()))
            assertEquals(listOf(RecordedHttpRequest("GET", "/v1/capabilities", null, "")), srv.requests)

            val lookupDirections = capability.selectableDirections("Haus", DictionaryLookupMode.LOOKUP)
            assertFalse(DictionaryDirection("de", "uk") in lookupDirections)
            assertTrue(DictionaryDirection("uk", "uk") in lookupDirections)
            val translationDirections = capability.selectableDirections("Haus", DictionaryLookupMode.TRANSLATE)
            assertTrue(DictionaryDirection("de", "uk") in translationDirections)
            assertTrue(DictionaryDirection("auto", "uk") in translationDirections)
            assertFalse(DictionaryDirection("uk", "uk") in translationDirections)
            assertFalse(DictionaryDirection("auto", "pl") in translationDirections)

            val engine = loadBundledEngine()
            fun confirm(text: String, selectedSource: String, target: String, mode: DictionaryLookupMode, expectedSource: String) {
                assertTrue(DictionaryDirection(selectedSource, target) in capability.selectableDirections(text, mode))
                val request = DictionaryLookupRequest(text, selectedSource, target)
                val disclosure = OptionalServerDictionaryClient.buildDisclosure(cfg, request, mode = mode)
                assertTrue("Direction: $expectedSource → $target" in disclosure.summaryText().lines())
                val result = OptionalServerDictionaryClient.lookupWithFallback(cfg, request, engine, true, mode = mode, cache = null)
                assertEquals(replies.getValue(Triple(text, expectedSource, target)), (result as ServerLookupOutcome.Success).translationText)
                val payload = srv.requests.last()
                assertEquals("POST", payload.method)
                assertEquals(
                    """{"text":"$text","source_lang":"$expectedSource","target_lang":"$target","mode":"${mode.wireValue}","allow_external_transfer":false}""",
                    payload.body,
                )
            }

            confirm("Haus", "de", "uk", DictionaryLookupMode.TRANSLATE, "de")
            confirm("книжка", "auto", "pl", DictionaryLookupMode.TRANSLATE, "uk")
            confirm("книжка", "uk", "de", DictionaryLookupMode.TRANSLATE, "uk")
            confirm("книжка", "auto", "en", DictionaryLookupMode.LOOKUP, "uk")
            confirm("house", "auto", "uk", DictionaryLookupMode.LOOKUP, "en")
        }
    }

    @Test
    fun absentDirectionListUsesConventionalPairsButExplicitlyEmptyListDoesNot() {
        val legacy = checkNotNull(OptionalServerDictionaryClient.parseCapabilities(
            """{"dictionary":{"modes":["lookup"]}}""",
        ))
        assertEquals(
            setOf(DictionaryDirection("auto", "en"), DictionaryDirection("uk", "en"), DictionaryDirection("en", "uk")),
            legacy.selectableDirections("книжка", DictionaryLookupMode.LOOKUP).toSet(),
        )
        assertTrue(legacy.selectableDirections("книжка", DictionaryLookupMode.TRANSLATE).isEmpty())
        val empty = checkNotNull(OptionalServerDictionaryClient.parseCapabilities(
            """{"dictionary":{"modes":["lookup"],"languagePairs":[]}}""",
        ))
        assertFalse(empty.supports("uk", "en", DictionaryLookupMode.LOOKUP))
        assertTrue(empty.selectableDirections("книжка", DictionaryLookupMode.LOOKUP).isEmpty())
    }

    @Test
    fun cachedMissReusesOfflineEntryForTheCurrentQueryLikeFreshMiss() {
        val engine = loadBundledEngine()
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { 200 to """{"status":"not_found","entries":[]}""" },
        ).use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val cache = ServerDictionaryCache()
            val original = DictionaryLookupRequest("книжка", "uk", "en")
            val quoted = original.copy(selectedText = "«Книжка»")
            fun lookup(request: DictionaryLookupRequest, usingCache: ServerDictionaryCache?) =
                OptionalServerDictionaryClient.lookupWithFallback(cfg, request, engine, true, cache = usingCache) as ServerLookupOutcome.Success

            assertFalse(lookup(original, cache).fromCache)
            val cachedMiss = lookup(quoted, cache)
            assertTrue(cachedMiss.fromCache)
            assertEquals(1, srv.requests.count { it.method == "POST" })
            val freshMiss = lookup(quoted, null)
            val offline = engine.lookup(quoted)
            assertTrue(offline.entries.isNotEmpty())
            assertEquals(freshMiss.result, cachedMiss.result)
            assertEquals(offline to true, DictionaryLookupGuard.chooseDisplayResultAfterServerSuccess(cachedMiss.result, offline))
            assertEquals(
                cachedMiss.result to false,
                DictionaryLookupGuard.chooseDisplayResultAfterServerSuccess(cachedMiss.result, offline.copy(resolvedSourceLang = "de")),
            )
        }
    }

    @Test
    fun declinedOptInMakesZeroServerRequests() {
        val engine = loadBundledEngine()
        val req = DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "en")
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { 200 to """{"entries":[]}""" },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            // Case 1: Feature disabled in config even if userConfirmedDisclosure = true
            val out1 = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(enabled = false, baseOrigin = srv.origin, bearerToken = "tok"),
                request = req,
                localEngine = engine,
                userConfirmedDisclosure = true,
                cache = cache,
            )
            assertTrue(out1 is ServerLookupOutcome.Disabled)

            // Case 2: Feature enabled in config, but user declined disclosure
            val out2 = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin, bearerToken = "tok"),
                request = req,
                localEngine = engine,
                userConfirmedDisclosure = false,
                cache = cache,
            )
            assertTrue(out2 is ServerLookupOutcome.Disabled)
            assertEquals("Declined opt-in must issue ZERO HTTP requests", 0, srv.requests.size)
        }
    }

    @Test
    fun approvedRequestSendsOnlySelectedWordUnlessContextSeparatelyApproved() {
        val engine = loadBundledEngine()
        val req = DictionaryLookupRequest("м’ячем", sourceLang = "uk", targetLang = "en")
        val okResp = """{
            "mode":"lookup","status":"found","source_id":"holos-server-uk-en-cc0","source_version":"sha256:v1",
            "translation":"ball",
            "entries":[{"headword":"м'яч","stressed":"м'яч","lemma":"м'яч","pos":"іменник","definition":"Пружна куляста іграшка.","translation":"ball","source_name":"Server Local UK-EN","license":"CC0"}]
        }"""
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { 200 to okResp },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin, bearerToken = "tok-123")

            // Word-only approval (no context)
            val out1 = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = req,
                localEngine = engine,
                userConfirmedDisclosure = true,
                approvedContext = null,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            )
            assertTrue(out1 is ServerLookupOutcome.Success)
            val post1 = srv.requests.last { it.method == "POST" }
            assertTrue(post1.body.contains("\"text\":\"м’ячем\""))
            assertTrue(post1.body.contains("\"mode\":\"lookup\""))
            assertFalse("Word-only request must NOT include approved_context", post1.body.contains("approved_context"))

            // Separately approved context -> distinct cache key & sends approved_context
            val out2 = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg.copy(allowApprovedContext = true),
                request = req,
                localEngine = engine,
                userConfirmedDisclosure = true,
                approvedContext = "Хлопці грали м’ячем.",
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            )
            assertTrue(out2 is ServerLookupOutcome.Success)
            assertFalse("Changed privacy/context setting must not hit word-only cache", (out2 as ServerLookupOutcome.Success).fromCache)
            val post2 = srv.requests.last { it.method == "POST" }
            assertTrue(post2.body.contains("\"approved_context\":\"Хлопці грали м’ячем.\""))
        }
    }

    @Test
    fun distinguishesLookupVsTranslationAndScopesCacheBySourceDirectionAndPrivacy() {
        val engine = loadBundledEngine()
        val versionRef = AtomicReference("sha256:v1")
        val postCount = AtomicInteger(0)

        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson(sourceVersion = versionRef.get()) },
            lookupHandler = { r ->
                postCount.incrementAndGet()
                val ver = versionRef.get()
                val isTranslate = r.body.contains("\"mode\":\"translate\"")
                val trans = if (ver == "sha256:v2") "family-v2" else "family"
                200 to """{
                    "mode":"${if (isTranslate) "translate" else "lookup"}",
                    "status":"found",
                    "source_id":"holos-server-uk-en-cc0",
                    "source_version":"$ver",
                    "translation":"$trans",
                    "entries":[{"headword":"сім'я","stressed":"сім'я́","lemma":"сім'я","pos":"іменник","definition":"Родина ($ver).","translation":"$trans","source_name":"Server Local UK-EN","license":"CC0"}]
                }"""
            },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin, bearerToken = "tok-cache")
            val req = DictionaryLookupRequest("сімʼєю", sourceLang = "uk", targetLang = "en")

            // 1. Lookup miss -> POST #1
            val r1 = OptionalServerDictionaryClient.lookupWithFallback(cfg, req, engine, true, mode = DictionaryLookupMode.LOOKUP, cache = cache) as ServerLookupOutcome.Success
            assertFalse(r1.fromCache)
            assertEquals(DictionaryLookupMode.LOOKUP, r1.mode)
            assertEquals(1, postCount.get())

            // 2. Identical Lookup with straight apostrophe variant -> cache HIT (still 1 POST!)
            val r2 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg,
                DictionaryLookupRequest("сім'єю", sourceLang = "uk", targetLang = "en"),
                engine,
                true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue("Expected cache hit for same normalized query/source/direction/privacy", r2.fromCache)
            assertEquals("сім'єю", r2.result.query)
            assertEquals(1, postCount.get())

            // 3. Translate mode -> distinct from Lookup -> POST #2
            val r3 = OptionalServerDictionaryClient.lookupWithFallback(cfg, req, engine, true, mode = DictionaryLookupMode.TRANSLATE, cache = cache) as ServerLookupOutcome.Success
            assertFalse(r3.fromCache)
            assertEquals(DictionaryLookupMode.TRANSLATE, r3.mode)
            assertEquals("family", r3.translationText)
            assertEquals(2, postCount.get())

            // 4. Changed direction (uk -> uk lookup) -> cache miss -> POST #3
            val r4 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg,
                DictionaryLookupRequest("сім'єю", sourceLang = "uk", targetLang = "uk"),
                engine,
                true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(r4.fromCache)
            assertEquals(3, postCount.get())

            // 5. Changed privacy setting (allowExternalProviderTransfer = true) -> cache miss -> POST #4
            val r5 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg.copy(allowExternalProviderTransfer = true),
                req,
                engine,
                true,
                mode = DictionaryLookupMode.LOOKUP,
                cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(r5.fromCache)
            assertEquals(4, postCount.get())

            // 6. Changed server source version (sha256:v2) -> invalidates cache -> POST #5
            versionRef.set("sha256:v2")
            val r6 = OptionalServerDictionaryClient.lookupWithFallback(cfg, req, engine, true, mode = DictionaryLookupMode.TRANSLATE, cache = cache) as ServerLookupOutcome.Success
            assertFalse("Changed server source version must miss cache", r6.fromCache)
            assertEquals("family-v2", r6.translationText)
            assertEquals("sha256:v2", r6.sourceVersion)
            assertEquals(5, postCount.get())
        }
    }

    @Test
    fun handlesStressedVsUnstressedUnavailablePairTimeoutOfflineAndOlderServerWithoutCapability() {
        val engine = loadBundledEngine()

        // 1. Older server without "dictionary" in /v1/capabilities -> Unsupported + clean local fallback
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to """{"apiVersion":1,"live":{"voice":"holos-uk"}}""" },
            lookupHandler = { 404 to """{"error":"not_found"}""" },
        ).use { olderSrv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = olderSrv.origin)
            assertNull(OptionalServerDictionaryClient.discoverCapability(cfg, AtomicBoolean()))
            val out = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("кни́жками", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                cache = ServerDictionaryCache(),
            )
            assertTrue("Expected Unsupported for older server, got $out", out is ServerLookupOutcome.Unsupported)
            assertEquals("книжка", (out as ServerLookupOutcome.Unsupported).fallback.entries.first().lemma)
            assertEquals(List(2) { RecordedHttpRequest("GET", "/v1/capabilities", null, "") }, olderSrv.requests)
        }

        // 2. Unavailable language pair (uk -> de) -> Unsupported + local fallback
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { 422 to """{"error":"unsupported_language_pair"}""" },
        ).use { srv ->
            val out = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin),
                request = DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "de"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                mode = DictionaryLookupMode.TRANSLATE,
                cache = ServerDictionaryCache(),
            )
            assertTrue("Expected Unsupported for uk->de, got $out", out is ServerLookupOutcome.Unsupported)
            assertEquals(DictionaryLookupStatus.MISSING_DICTIONARY, (out as ServerLookupOutcome.Unsupported).fallback.status)
        }

        // 3. Stressed vs unstressed cache separation (за́мок vs замо́к)
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { r ->
                if (r.body.contains("замо\u0301к")) {
                    200 to """{"mode":"lookup","status":"found","translation":"lock","entries":[{"headword":"замок","stressed":"замо́к","lemma":"замок","pos":"іменник","definition":"Пристрій для замикання.","translation":"lock"}]}"""
                } else {
                    200 to """{"mode":"lookup","status":"found","translation":"castle","entries":[{"headword":"замок","stressed":"за́мок","lemma":"замок","pos":"іменник","definition":"Фортеця.","translation":"castle"}]}"""
                }
            },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val lockRes = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("замо\u0301к", "uk", "en"), engine, true, cache = cache
            ) as ServerLookupOutcome.Success
            val castleRes = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("за\u0301мок", "uk", "en"), engine, true, cache = cache
            ) as ServerLookupOutcome.Success
            assertEquals("lock", lockRes.translationText)
            assertEquals("castle", castleRes.translationText)
            assertFalse(castleRes.fromCache)

            val editedQuery = "За\u0301мок"
            val edited = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest(editedQuery, "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(edited.fromCache)
            assertEquals("castle", edited.translationText)
            assertEquals(editedQuery, edited.result.query)
            assertEquals("замок", edited.result.normalizedQuery)
            assertTrue(DictionaryLookupGuard.isSnapshotCoherent(edited.result, editedQuery, "en"))
            assertFalse(DictionaryLookupGuard.isSnapshotCoherent(edited.result, "замо\u0301к", "en"))
            assertFalse(DictionaryLookupGuard.shouldAcceptServerCallback(1L, 2L, "за\u0301мок", editedQuery, "en", "en"))

            val unstressed = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("замок", "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse("Unstressed lookup must not reuse a stressed homograph response", unstressed.fromCache)
        }

        // 4. Timeout -> Timeout outcome + local fallback
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { 200 to """{"entries":[]}""" },
            delayMs = 900L,
        ).use { slowSrv ->
            val out = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(enabled = true, baseOrigin = slowSrv.origin, timeoutMs = 250),
                request = DictionaryLookupRequest("столом", sourceLang = "uk", targetLang = "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                cache = ServerDictionaryCache(),
            )
            assertTrue("Expected Timeout, got $out", out is ServerLookupOutcome.Timeout)
            assertEquals("стіл", (out as ServerLookupOutcome.Timeout).fallback.entries.first().lemma)
        }

        // 5. Offline / unreachable server -> Unavailable + local fallback
        val deadPort = ServerSocket(0).use { it.localPort }
        val offlineOut = OptionalServerDictionaryClient.lookupWithFallback(
            config = OptionalServerLookupConfig(enabled = true, baseOrigin = "http://127.0.0.1:$deadPort", timeoutMs = 500),
            request = DictionaryLookupRequest("чита́ла", sourceLang = "uk", targetLang = "en"),
            localEngine = engine,
            userConfirmedDisclosure = true,
            cache = ServerDictionaryCache(),
        )
        assertTrue("Expected Unavailable on closed port, got $offlineOut", offlineOut is ServerLookupOutcome.Unavailable)
        assertEquals("читати", (offlineOut as ServerLookupOutcome.Unavailable).fallback.entries.first().lemma)
    }

    @Test
    fun turkishDottedITranslationsHaveIndependentCacheEntriesInEitherOrder() {
        val engine = loadBundledEngine()
        val translations = mapOf("KIR" to "зламай", "KİR" to "бруд")
        val caps = """{"dictionary":{"sourceId":"tr-uk","sourceVersion":"v1","modes":["translate"],
            "languagePairs":[{"source":"tr","target":"uk","modes":["translate"]}]}}"""
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to caps },
            lookupHandler = { request ->
                val query = BoundedJson(request.body).read()["text"] as String
                val translation = translations.getValue(query)
                200 to """{"status":"found","translation":"$translation",
                    "entries":[{"headword":"$query","translation":"$translation"}]}"""
            },
        ).use { srv ->
            val config = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val words = translations.keys.toList()
            for (order in listOf(words, words.reversed())) {
                val cache = ServerDictionaryCache()
                val before = srv.requests.size
                for (repeat in listOf(false, true)) {
                    for (query in order) {
                        val outcome = OptionalServerDictionaryClient.lookupWithFallback(
                            config, DictionaryLookupRequest(query, "tr", "uk"), engine, true,
                            mode = DictionaryLookupMode.TRANSLATE, cache = cache,
                        ) as ServerLookupOutcome.Success
                        assertEquals(repeat, outcome.fromCache)
                        assertEquals(translations.getValue(query), outcome.translationText)
                        assertEquals(translations.getValue(query), outcome.result.entries.single().translation)
                        assertTrue(DictionaryLookupGuard.isSnapshotCoherent(outcome.result, query, "uk"))
                    }
                }
                val posts = srv.requests.drop(before).filter { it.method == "POST" }
                assertEquals(order, posts.map { BoundedJson(it.body).read()["text"] })
            }
        }
    }

    @Test
    fun serverCacheMatchesCanonicallyEquivalentUnicodeWhilePreservingRawQueryAndStress() {
        val engine = loadBundledEngine()
        val postCount = AtomicInteger(0)
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { r ->
                postCount.incrementAndGet()
                val payload = BoundedJson(r.body).read()
                val submitted = payload["text"] as? String ?: ""
                if (UkrainianMorphology.COMBINING_ACUTE in submitted) {
                    200 to """{"mode":"lookup","status":"found","source_id":"holos-server-uk-en-cc0","source_version":"sha256:v1","translation":"train-stressed","entries":[{"headword":"поїзд","stressed":"пої\u0301зд","lemma":"поїзд","pos":"іменник","definition":"Потяг.","translation":"train-stressed"}]}"""
                } else {
                    200 to """{"mode":"lookup","status":"found","source_id":"holos-server-uk-en-cc0","source_version":"sha256:v1","translation":"train","entries":[{"headword":"поїзд","stressed":"поїзд","lemma":"поїзд","pos":"іменник","definition":"Потяг.","translation":"train"}]}"""
                }
            },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)

            // 1. NFC unstressed -> miss (POST #1), preserves raw query on wire
            val r1 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("поїзд", "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(r1.fromCache)
            assertEquals("train", r1.translationText)
            assertTrue(srv.requests.last { it.method == "POST" }.body.contains("\"text\":\"поїзд\""))

            // 2. NFD unstressed -> cache HIT, rebinds raw NFD query for UI/save guards
            val nfd = "по\u0456\u0308зд"
            val r2 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest(nfd, "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(r2.fromCache)
            assertEquals(nfd, r2.result.query)
            assertEquals("поїзд", r2.result.normalizedQuery)
            assertTrue(DictionaryLookupGuard.isSnapshotCoherent(r2.result, nfd, "en"))
            assertEquals(1, postCount.get())

            // 3. Stressed NFD -> cache MISS (distinct from unstressed), preserves raw stressed NFD on wire
            val nfdStressed = "по\u0456\u0308\u0301зд"
            val r3 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest(nfdStressed, "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(r3.fromCache)
            assertEquals("train-stressed", r3.translationText)
            assertEquals(2, postCount.get())
            assertTrue(srv.requests.last { it.method == "POST" }.body.contains("\"text\":\"$nfdStressed\""))

            // 4. Stressed NFC -> cache HIT against stressed NFD entry
            val nfcStressed = "пої\u0301зд"
            val r4 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest(nfcStressed, "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(r4.fromCache)
            assertEquals(nfcStressed, r4.result.query)
            assertEquals(2, postCount.get())

            // 5. Distinct letter `і` (`поізд`) -> cache MISS
            val r5 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("поізд", "uk", "en"), engine, true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(r5.fromCache)
            assertEquals(3, postCount.get())
        }
    }

    @Test
    fun parsesBoundedServerDictionaryResponseWithTruncationMetadata() {
        val engine = loadBundledEngine()
        val entriesJson = (1..100).joinToString(",") { i ->
            """{"headword":"ключ","stressed":"ключ","lemma":"ключ","pos":"іменник","definition":"Значення $i.","translation":"key $i"}"""
        }
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = {
                200 to """{"mode":"lookup","status":"ambiguous","truncated":true,"total_matches":1600,"returned_matches":100,"entries":[$entriesJson]}"""
            },
        ).use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val out = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("ключ", "uk", "en"), engine, true, cache = ServerDictionaryCache(),
            ) as ServerLookupOutcome.Success
            assertEquals(DictionaryLookupStatus.AMBIGUOUS, out.result.status)
            assertEquals(100, out.result.entries.size)
            assertTrue(out.result.truncated)
            assertEquals(1600, out.result.totalMatches)
        }
    }

    @Test
    fun lookupAdmitsExampleOnlyServerEntryAndCachesItWhileTranslateStillRequiresTranslation() {
        val engine = loadBundledEngine()
        val postCount = AtomicInteger(0)
        val capsJson = """{
            "apiVersion": 1,
            "dictionary": {
                "version": 1,
                "endpoint": "/v1/dictionary/lookup",
                "modes": ["lookup", "translate"],
                "sourceId": "demo",
                "sourceVersion": "sha256:v1",
                "sources": [{"id": "demo", "name": "Demo Monolingual", "sourceLang": "en", "targetLang": "en", "localOnly": true}],
                "languagePairs": [
                    {"source": "en", "target": "en", "modes": ["lookup"]},
                    {"source": "en", "target": "uk", "modes": ["lookup", "translate"]}
                ],
                "externalTransfer": false,
                "privacyPolicy": "no_retention_local_only"
            }
        }"""
        MiniDictionaryServer(
            capabilitiesProvider = { 200 to capsJson },
            lookupHandler = { r ->
                postCount.incrementAndGet()
                val payload = BoundedJson(r.body).read()
                when (payload["text"] as? String) {
                    "quay" -> 200 to """{
                        "mode":"${payload["mode"]}",
                        "status":"found",
                        "source_id":"demo",
                        "source_version":"sha256:v1",
                        "entries":[{"headword":"quay","stressed":"quay","lemma":"quay","pos":"noun","definition":"","translation":"","example":"The ferry is at the quay."}]
                    }"""
                    "wharf" -> 200 to """{
                        "mode":"lookup",
                        "status":"found",
                        "source_id":"demo",
                        "source_version":"sha256:v1",
                        "entries":[{"headword":"wharf","stressed":"wharf","lemma":"wharf","pos":"noun","definition":"A platform built along the water.","translation":"","example":"The ship is by the wharf."}]
                    }"""
                    else -> 200 to """{"mode":"lookup","status":"not_found","source_id":"demo","source_version":"sha256:v1","entries":[]}"""
                }
            },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)

            // 1. Lookup admits example-only entry and displays it cleanly.
            val quayLookup = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("quay", "en", "en"), engine, true, mode = DictionaryLookupMode.LOOKUP, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(quayLookup.fromCache)
            assertEquals(DictionaryLookupStatus.FOUND, quayLookup.result.status)
            assertEquals(1, quayLookup.result.entries.size)
            assertEquals("quay", quayLookup.result.entries.single().headword)
            assertEquals("", quayLookup.result.entries.single().definition)
            assertEquals("", quayLookup.result.entries.single().translation)
            assertEquals("The ferry is at the quay.", quayLookup.result.entries.single().example)
            assertEquals(1, postCount.get())

            // 2. Cached lookup preserves the example-only entry.
            val quayCached = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("QUAY", "en", "en"), engine, true, mode = DictionaryLookupMode.LOOKUP, cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(quayCached.fromCache)
            assertEquals(DictionaryLookupStatus.FOUND, quayCached.result.status)
            assertEquals("The ferry is at the quay.", quayCached.result.entries.single().example)
            assertEquals(1, postCount.get())

            // 3. Control with definition + example works as before.
            val wharfLookup = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("wharf", "en", "en"), engine, true, mode = DictionaryLookupMode.LOOKUP, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(DictionaryLookupStatus.FOUND, wharfLookup.result.status)
            assertEquals("A platform built along the water.", wharfLookup.result.entries.single().definition)
            assertEquals("The ship is by the wharf.", wharfLookup.result.entries.single().example)

            // 4. Genuine no-match still maps to NOT_FOUND and preserves any local fallback via guard.
            val noMatch = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("shadows", "en", "uk"), engine, true, mode = DictionaryLookupMode.LOOKUP, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(DictionaryLookupStatus.NOT_FOUND, noMatch.result.status)
            assertTrue(noMatch.result.entries.isEmpty())
            val localOffline = engine.lookup(DictionaryLookupRequest("shadows", "en", "uk"))
            assertEquals(localOffline to true, DictionaryLookupGuard.chooseDisplayResultAfterServerSuccess(noMatch.result, localOffline))

            // 5. Translate mode still requires a translation and never presents an example as one.
            val quayTranslate = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, DictionaryLookupRequest("quay", "en", "uk"), engine, true, mode = DictionaryLookupMode.TRANSLATE, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(DictionaryLookupStatus.NOT_FOUND, quayTranslate.result.status)
            assertTrue(quayTranslate.result.entries.isEmpty())
            assertEquals("", quayTranslate.translationText)
        }
    }

    @Test
    fun r583_serverPaginationLoads101stSenseFromFreshAndCachedPagesAndGuardsEdgeCases() {
        val engine = loadBundledEngine()
        val allEntries = (1..101).map { i ->
            val num = String.format("%03d", i)
            """{"headword":"open","stressed":"open","lemma":"open","pos":"verb","definition":"Sense $num","translation":"переклад $num"}"""
        }
        val versionRef = AtomicReference("sha256:v1")
        val observedOffsets = CopyOnWriteArrayList<Int>()

        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson(sourceVersion = versionRef.get()) },
            lookupHandler = { req ->
                val payload = BoundedJson(req.body).read()
                val offset = (payload["offset"] as? Number)?.toInt() ?: 0
                observedOffsets.add(offset)
                val slice = allEntries.drop(offset).take(100)
                val truncated = offset + slice.size < allEntries.size
                200 to """{
                    "mode":"lookup",
                    "status":"${if (slice.isEmpty()) "not_found" else "ambiguous"}",
                    "source_id":"holos-server-uk-en-cc0",
                    "source_version":"${versionRef.get()}",
                    "total_matches":${allEntries.size},
                    "returned_matches":${slice.size},
                    "truncated":$truncated,
                    "entries":[${slice.joinToString(",")}]
                }"""
            },
        ).use { srv ->
            val cache = ServerDictionaryCache()
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val req = DictionaryLookupRequest("open", sourceLang = "en", targetLang = "uk")

            // 1. Initial lookup returns 100 of 101 with continuation at offset 100
            val page1 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, req, engine, userConfirmedDisclosure = true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertFalse(page1.fromCache)
            assertEquals(100, page1.result.entries.size)
            assertEquals("Sense 100", page1.result.entries.last().definition)
            assertTrue(page1.result.truncated)
            assertEquals(101, page1.result.totalMatches)
            assertEquals(100, page1.continuation?.nextOffset)

            // 2. Repeat lookup from cache still offers continuation to reach the 101st sense
            val cachedPage1 = OptionalServerDictionaryClient.lookupWithFallback(
                cfg, req, engine, userConfirmedDisclosure = true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertTrue(cachedPage1.fromCache)
            assertEquals(100, cachedPage1.result.entries.size)
            assertTrue(cachedPage1.result.truncated)
            val cont = checkNotNull(cachedPage1.continuation)
            assertEquals(100, cont.nextOffset)
            assertTrue(DictionaryLookupGuard.isContinuationCoherent(cont, cachedPage1.result, "open", "uk", srv.origin))

            // 3. Stale selection / direction / origin guards reject mismatched continuations
            assertFalse(DictionaryLookupGuard.isContinuationCoherent(cont, cachedPage1.result, "close", "uk", srv.origin))
            assertFalse(DictionaryLookupGuard.isContinuationCoherent(cont, cachedPage1.result, "open", "en", srv.origin))
            assertFalse(DictionaryLookupGuard.isContinuationCoherent(cont, cachedPage1.result, "open", "uk", "http://127.0.0.1:1"))
            val wrongOrigin = OptionalServerDictionaryClient.loadNextPage(
                cfg.copy(baseOrigin = "http://127.0.0.1:1"), cachedPage1.result, cont, cache = cache,
            )
            assertTrue(wrongOrigin is ServerLookupOutcome.Unsupported)
            val wrongSelection = OptionalServerDictionaryClient.loadNextPage(
                cfg, cachedPage1.result.copy(query = "close"), cont, cache = cache,
            )
            assertTrue(wrongSelection is ServerLookupOutcome.Unsupported)
            val oversizedText = OptionalServerDictionaryClient.loadNextPage(
                cfg, cachedPage1.result, cont.copy(maxTextCodePoints = 2), cache = cache,
            )
            assertTrue(oversizedText is ServerLookupOutcome.Unsupported)

            // 4. Source-version drift mid-pagination is rejected
            versionRef.set("sha256:v2")
            val drifted = OptionalServerDictionaryClient.loadNextPage(cfg, cachedPage1.result, cont, cache = cache)
            assertTrue(drifted is ServerLookupOutcome.Unsupported)
            versionRef.set("sha256:v1")

            // 5. Load next page from cached continuation reaches Sense 101 and keeps entries 1..100
            val page2 = OptionalServerDictionaryClient.loadNextPage(
                cfg, cachedPage1.result, cont, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(101, page2.result.entries.size)
            assertEquals("Sense 001", page2.result.entries.first().definition)
            assertEquals("Sense 101", page2.result.entries.last().definition)
            assertFalse(page2.result.truncated)
            assertNull(page2.continuation)
            assertTrue("Expected offset 100 to be requested", 100 in observedOffsets)
        }
    }

    @Test
    fun r583_advancesByReturnedMatchesOnByteBoundedPagesAndStopsOnZeroProgress() {
        val engine = loadBundledEngine()
        val entries = (1..7).map { i ->
            """{"headword":"set","stressed":"set","lemma":"set","pos":"verb","definition":"Def $i","translation":"tr $i"}"""
        }
        val requestedOffsets = CopyOnWriteArrayList<Int>()
        val zeroProgressMode = AtomicBoolean(false)

        MiniDictionaryServer(
            capabilitiesProvider = { 200 to standardCapsJson() },
            lookupHandler = { req ->
                val payload = BoundedJson(req.body).read()
                val offset = (payload["offset"] as? Number)?.toInt() ?: 0
                requestedOffsets.add(offset)
                if (zeroProgressMode.get()) {
                    200 to """{
                        "mode":"lookup","status":"ambiguous","source_id":"holos-server-uk-en-cc0",
                        "source_version":"sha256:v1","total_matches":7,"returned_matches":0,"truncated":true,"entries":[]
                    }"""
                } else {
                    // Simulate a byte budget capping each page to 3 entries even if limit=50 was requested
                    val slice = entries.drop(offset).take(3)
                    val truncated = offset + slice.size < entries.size
                    200 to """{
                        "mode":"lookup","status":"ambiguous","source_id":"holos-server-uk-en-cc0",
                        "source_version":"sha256:v1","total_matches":7,"returned_matches":${slice.size},
                        "truncated":$truncated,"entries":[${slice.joinToString(",")}]
                    }"""
                }
            },
        ).use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val req = DictionaryLookupRequest("set", sourceLang = "en", targetLang = "uk")

            val p1 = OptionalServerDictionaryClient.lookupWithFallback(cfg, req, engine, true, cache = null) as ServerLookupOutcome.Success
            assertEquals(3, p1.result.entries.size)
            assertEquals(3, p1.continuation?.nextOffset)

            // Request limit=50; server byte budget returns only 3, so next offset must be 6 (not 53)
            val p2 = OptionalServerDictionaryClient.loadNextPage(
                cfg, p1.result, checkNotNull(p1.continuation), limit = 50, cache = null,
            ) as ServerLookupOutcome.Success
            assertEquals(6, p2.result.entries.size)
            assertEquals(6, p2.continuation?.nextOffset)

            // Final page returns remaining 1 entry
            val p3 = OptionalServerDictionaryClient.loadNextPage(
                cfg, p2.result, checkNotNull(p2.continuation), limit = 50, cache = null,
            ) as ServerLookupOutcome.Success
            assertEquals(7, p3.result.entries.size)
            assertEquals("Def 7", p3.result.entries.last().definition)
            assertFalse(p3.result.truncated)
            assertNull(p3.continuation)
            assertEquals(listOf(0, 3, 6), requestedOffsets.toList())

            // Zero-progress guard: if server replies returned_matches=0 with truncated=true, stop cleanly
            zeroProgressMode.set(true)
            val zeroRes = OptionalServerDictionaryClient.loadNextPage(
                cfg, p1.result, checkNotNull(p1.continuation), cache = null,
            ) as ServerLookupOutcome.Success
            assertEquals(3, zeroRes.result.entries.size)
            assertFalse(zeroRes.result.truncated)
            assertNull(zeroRes.continuation)
        }
    }
}
