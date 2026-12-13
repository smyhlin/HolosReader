package com.holos.reader.dictionary

import com.holos.reader.ui.DictionaryLookupGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LaneIDictionaryTest {

    private fun loadBundledEngine(): LocalDictionaryEngine {
        val assetsDir = File("src/main/assets/dictionaries")
        val ukEn = File(assetsDir, "holos_uk_en_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        return LocalDictionaryEngine(listOf(ukEn))
    }

    private class LoopbackHttp(private val handler: (method: String, path: String) -> Pair<Int, String>) : AutoCloseable {
        private val socket = ServerSocket(0)
        private val running = AtomicBoolean(true)
        val origin: String get() = "http://127.0.0.1:${socket.localPort}"
        private val thread = Thread {
            while (running.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                try {
                    client.use { s ->
                        val inp = s.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var prev3 = 0; var prev2 = 0; var prev1 = 0
                        while (true) {
                            val b = inp.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                            prev3 = prev2; prev2 = prev1; prev1 = b
                        }
                        val headerText = headerBuf.toString(StandardCharsets.US_ASCII.name())
                        val lines = headerText.split("\r\n")
                        val reqLine = lines.firstOrNull() ?: return@use
                        val parts = reqLine.split(' ')
                        val method = parts.getOrNull(0).orEmpty()
                        val path = parts.getOrNull(1).orEmpty()
                        var contentLength = 0
                        for (line in lines.drop(1)) {
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) {
                            val bodyBuf = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = inp.read(bodyBuf, read, contentLength - read)
                                if (n <= 0) break
                                read += n
                            }
                        }
                        val (code, body) = handler(method, path)
                        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
                        val statusText = if (code == 200) "OK" else "Error"
                        val resp = "HTTP/1.1 $code $statusText\r\n" +
                            "Content-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                        s.getOutputStream().write(bodyBytes)
                        s.getOutputStream().flush()
                    }
                } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            try { socket.close() } catch (_: Exception) {}
            thread.join(1000)
        }
    }

    @Test
    fun r396_stressedHomographWithSurroundingPunctuationRanksSelectedStressFirst() {
        val engine = loadBundledEngine()

        val plainLock = engine.lookup(DictionaryLookupRequest("замо́к", "uk", "en"))
        val quotedLock = engine.lookup(DictionaryLookupRequest("«замо́к»", "uk", "en"))
        val exclLock = engine.lookup(DictionaryLookupRequest("замо́к!", "uk", "en"))
        val quotedCastle = engine.lookup(DictionaryLookupRequest("«за́мок»", "uk", "en"))
        val unstressed = engine.lookup(DictionaryLookupRequest("замок", "uk", "en"))

        assertTrue(plainLock.entries.first().translation.contains("lock", ignoreCase = true))
        assertTrue(quotedLock.entries.first().translation.contains("lock", ignoreCase = true))
        assertTrue(exclLock.entries.first().translation.contains("lock", ignoreCase = true))
        assertTrue(quotedCastle.entries.first().translation.contains("castle", ignoreCase = true))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, unstressed.status)
        assertEquals(2, unstressed.entries.size)
        assertEquals("«замо́к»", quotedLock.query)
    }

    @Test
    fun r395_homographVocabularyCardsHaveDistinctSenseKeysWhileResaveMatches() {
        val castle = VocabularyEntry(
            bookId = "book-1",
            editionKey = "ed-1",
            surfaceForm = "за́мок",
            lemma = "замок",
            stressedForm = "за́мок",
            definition = "fortified residence",
            translation = "castle; fortress",
            sourceLang = "uk",
            targetLang = "en",
            dictionaryName = "Test",
            contextSnippet = "Старий за́мок",
            spineIndex = 0,
            blockIndex = 1,
        )
        val lock = castle.copy(
            surfaceForm = "замо́к",
            stressedForm = "замо́к",
            definition = "fastening device",
            translation = "lock; padlock",
            contextSnippet = "Зачини замо́к",
        )
        val castleResaved = castle.copy(contextSnippet = "Інший контекст", blockIndex = 5)
        val sameStressDiffSense = castle.copy(definition = "palace", translation = "palace")

        assertNotEquals(VocabularyStore.senseKey(castle), VocabularyStore.senseKey(lock))
        assertNotEquals(VocabularyStore.senseKey(castle), VocabularyStore.senseKey(sameStressDiffSense))
        assertEquals(VocabularyStore.senseKey(castle), VocabularyStore.senseKey(castleResaved))
    }

    @Test
    fun r363_and_r378_dialogGuardFencesStaleQuerySavesAndPreservesLocalOnServerMiss() {
        val engine = loadBundledEngine()
        val localHit = engine.lookup(DictionaryLookupRequest("книжка", "uk", "en"))
        assertTrue(localHit.entries.isNotEmpty())

        assertTrue(DictionaryLookupGuard.isSnapshotCoherent(localHit, "книжка", "en"))
        assertFalse(DictionaryLookupGuard.isSnapshotCoherent(localHit, "замок", "en"))
        assertFalse(DictionaryLookupGuard.isSnapshotCoherent(localHit, "книжка", "uk"))

        assertTrue(DictionaryLookupGuard.shouldAcceptServerCallback(2L, 2L, "книжка", "книжка", "en", "en"))
        assertFalse(DictionaryLookupGuard.shouldAcceptServerCallback(1L, 2L, "книжка", "книжка", "en", "en"))
        assertFalse(DictionaryLookupGuard.shouldAcceptServerCallback(2L, 2L, "книжка", "замок", "en", "en"))

        val serverMiss = DictionaryLookupResult(
            query = "книжка",
            normalizedQuery = "книжка",
            resolvedSourceLang = "uk",
            targetLang = "en",
            status = DictionaryLookupStatus.NOT_FOUND,
            entries = emptyList(),
            alternatives = emptyList(),
            isOfflineLocal = false,
        )
        val (chosen, preservedLocal) = DictionaryLookupGuard.chooseDisplayResultAfterServerSuccess(serverMiss, localHit)
        assertTrue(preservedLocal)
        assertEquals(localHit, chosen)
    }

    @Test
    fun r367_mismatchedServerSourceVersionDoesNotPoisonDiscoveryCacheEntry() {
        val postCalls = AtomicInteger(0)
        val replyVersion = AtomicReference("ver-B")
        val replyTranslation = AtomicReference("lighthouse")

        val capJson = """
            {
              "dictionary": {
                "version": 1,
                "endpoint": "/v1/dictionary/lookup",
                "modes": ["lookup", "translate"],
                "sourceId": "pack-main",
                "sourceVersion": "ver-A",
                "maxTextCodePoints": 128,
                "maxContextCodePoints": 256,
                "languagePairs": [{"source": "uk", "target": "en", "modes": ["lookup", "translate"]}]
              }
            }
        """.trimIndent()

        LoopbackHttp { _, path ->
            if (path == "/v1/capabilities") {
                200 to capJson
            } else {
                postCalls.incrementAndGet()
                200 to """
                    {
                      "status": "found",
                      "query": "маяк",
                      "sourceLang": "uk",
                      "targetLang": "en",
                      "source_id": "pack-main",
                      "source_version": "${replyVersion.get()}",
                      "entries": [{
                        "headword": "маяк",
                        "stressedHeadword": "мая́к",
                        "lemma": "маяк",
                        "partOfSpeech": "n.",
                        "definition": "signal tower",
                        "translation": "${replyTranslation.get()}"
                      }]
                    }
                """.trimIndent()
            }
        }.use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin)
            val cache = ServerDictionaryCache()
            val req = DictionaryLookupRequest("маяк", "uk", "en")
            val engine = loadBundledEngine()

            val first = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg, request = req, localEngine = engine,
                userConfirmedDisclosure = true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals("ver-B", first.sourceVersion)
            assertEquals("lighthouse", first.result.entries.first().translation)
            assertEquals(1, postCalls.get())

            replyVersion.set("ver-A")
            replyTranslation.set("beacon")
            val second = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg, request = req, localEngine = engine,
                userConfirmedDisclosure = true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(2, postCalls.get())
            assertFalse(second.fromCache)
            assertEquals("ver-A", second.sourceVersion)
            assertEquals("beacon", second.result.entries.first().translation)

            val third = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg, request = req, localEngine = engine,
                userConfirmedDisclosure = true, cache = cache,
            ) as ServerLookupOutcome.Success
            assertEquals(2, postCalls.get())
            assertTrue(third.fromCache)
            assertEquals("beacon", third.result.entries.first().translation)
        }
    }

    @Test
    fun r379_enforcesAdvertisedUnicodeCodePointLimitsBeforePost() {
        val postCalls = AtomicInteger(0)
        val capJson = """
            {
              "dictionary": {
                "version": 1,
                "endpoint": "/v1/dictionary/lookup",
                "modes": ["lookup"],
                "sourceId": "pack-1",
                "sourceVersion": "v1",
                "maxTextCodePoints": 128,
                "maxContextCodePoints": 256,
                "languagePairs": [{"source": "uk", "target": "en", "modes": ["lookup"]}]
              }
            }
        """.trimIndent()

        LoopbackHttp { _, path ->
            if (path == "/v1/capabilities") {
                200 to capJson
            } else {
                postCalls.incrementAndGet()
                200 to """{"status":"not_found","entries":[]}"""
            }
        }.use { srv ->
            val cfg = OptionalServerLookupConfig(enabled = true, baseOrigin = srv.origin, allowApprovedContext = true)
            val engine = loadBundledEngine()

            val exact128 = "a".repeat(127) + "\uD83D\uDCD6"
            assertEquals(128, exact128.codePointCount(0, exact128.length))
            assertEquals(129, exact128.length)
            val ok = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest(exact128, "uk", "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
            )
            assertTrue(ok is ServerLookupOutcome.Success)
            assertEquals(1, postCalls.get())

            val over129 = exact128 + "b"
            val tooLongText = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest(over129, "uk", "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
            )
            assertTrue(tooLongText is ServerLookupOutcome.Unsupported)
            assertTrue((tooLongText as ServerLookupOutcome.Unsupported).reason.contains("129/128"))
            assertEquals(1, postCalls.get())

            val overCtx = "c".repeat(256) + "\uD83D\uDCD6"
            val tooLongCtx = OptionalServerDictionaryClient.lookupWithFallback(
                config = cfg,
                request = DictionaryLookupRequest("книжка", "uk", "en"),
                localEngine = engine,
                userConfirmedDisclosure = true,
                approvedContext = overCtx,
            )
            assertTrue(tooLongCtx is ServerLookupOutcome.Unsupported)
            assertTrue((tooLongCtx as ServerLookupOutcome.Unsupported).reason.contains("257/256"))
            assertEquals(1, postCalls.get())
        }
    }

    @Test
    fun r564_explicitStressMissInMonolingualPackFallsBackToCompatibleBilingualSense() {
        val assetsDir = File("src/main/assets/dictionaries")
        val bundledUkEn = File(assetsDir, "holos_uk_en_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        val monoUkLock = listOf(
            "# id: uk-lock",
            "# source_lang: uk",
            "# target_lang: uk",
            "замок\tзамо\u0301к\tіменник\tПристрій для замикання дверей.",
        ).joinToString("\n").byteInputStream(StandardCharsets.UTF_8).use { HdictPack.parse(it, "uk-lock") }
        val engine = LocalDictionaryEngine(listOf(monoUkLock, bundledUkEn))

        // 1. Explicit castle stress (plain and quoted) in UK->UK selects bundled UK->EN castle first
        for (castleQuery in listOf("за\u0301мок", "«за\u0301мок»")) {
            val res = engine.lookup(DictionaryLookupRequest(castleQuery, sourceLang = "uk", targetLang = "uk"))
            assertTrue("Expected castle hit for $castleQuery", res.entries.isNotEmpty())
            val first = res.entries.first()
            assertEquals("за\u0301мок", first.stressedHeadword)
            assertTrue(first.translation.contains("castle", ignoreCase = true))
            assertEquals("uk", first.sourceLang)
            assertEquals("en", first.targetLang)
            // Does not pull duplicate UK->EN lock sense when monolingual lock already exists
            assertEquals(2, res.entries.size)
            assertEquals("uk", res.entries[1].targetLang)
        }

        // 2. Exact monolingual stressed lock keeps precedence with UK->UK only
        val lockRes = engine.lookup(DictionaryLookupRequest("замо\u0301к", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, lockRes.status)
        assertEquals("uk", lockRes.entries.single().targetLang)
        assertEquals("замо\u0301к", lockRes.entries.single().stressedHeadword)

        // 3. Unstressed query keeps monolingual lock first
        val unstressed = engine.lookup(DictionaryLookupRequest("замок", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, unstressed.status)
        assertEquals("uk", unstressed.entries.single().targetLang)

        // 4. Ordinary missing-lemma fallback in UK->UK still works
        val missingLemma = engine.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, missingLemma.status)
        assertEquals("en", missingLemma.entries.single().targetLang)
        assertTrue(missingLemma.entries.single().translation.contains("book", ignoreCase = true))

        // 5. Explicit UK->EN still works
        val explicitEn = engine.lookup(DictionaryLookupRequest("за\u0301мок", sourceLang = "uk", targetLang = "en"))
        assertTrue(explicitEn.entries.first().translation.contains("castle", ignoreCase = true))
    }

    @Test
    fun r565_preservesDistinctExamplesInLocalDedupAndSenseChipLabels() {
        fun buildEngine(rows: List<String>): LocalDictionaryEngine {
            val hdict = buildString {
                appendLine("# id: quay-examples")
                appendLine("# source_lang: en")
                appendLine("# target_lang: uk")
                rows.forEach { appendLine(it) }
            }
            return LocalDictionaryEngine(listOf(HdictPack.parse(hdict.byteInputStream(StandardCharsets.UTF_8), "quay-examples")))
        }

        val row1 = "quay\tquay\tnoun\tA landing place.\tпричал\tThe ferry is at the quay."
        val row2 = "quay\tquay\tnoun\tA landing place.\tпричал\tWe walked along the quay."
        val dup1 = "quay\tquay\tnoun\tA landing place.\tпричал\tThe ferry is at the quay."

        // Forward order: 2 unique examples survive, exact duplicate collapses
        val fwd = buildEngine(listOf(row1, row2, dup1)).lookup(DictionaryLookupRequest("quay", "en", "uk"))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, fwd.status)
        assertEquals(listOf("The ferry is at the quay.", "We walked along the quay."), fwd.entries.map { it.example })

        // Reversed order: both unique examples still survive
        val rev = buildEngine(listOf(row2, dup1, row1)).lookup(DictionaryLookupRequest("quay", "en", "uk"))
        assertEquals(listOf("We walked along the quay.", "The ferry is at the quay."), rev.entries.map { it.example })

        // Chip labels distinguish identical headword/POS/definition/translation by example
        val fwdLabels = DictionaryLookupGuard.formatSenseChipLabels(fwd.entries)
        assertEquals(2, fwdLabels.distinct().size)
        assertTrue(fwdLabels[0].contains("The ferry is at the quay."))
        assertTrue(fwdLabels[1].contains("We walked along the quay."))

        // Blank definition and blank translation: distinct examples still survive and get distinct labels
        val exOnly1 = "quay\tquay\tnoun\t\t\tThe ferry is at the quay."
        val exOnly2 = "quay\tquay\tnoun\t\t\tWe walked along the quay."
        val exOnlyRes = buildEngine(listOf(exOnly1, exOnly2, exOnly1)).lookup(DictionaryLookupRequest("quay", "en", "uk"))
        assertEquals(2, exOnlyRes.entries.size)
        val exOnlyLabels = DictionaryLookupGuard.formatSenseChipLabels(exOnlyRes.entries)
        assertEquals(2, exOnlyLabels.distinct().size)
        assertTrue(exOnlyLabels[0].contains("The ferry is at the quay."))
        assertTrue(exOnlyLabels[1].contains("We walked along the quay."))

        // Long shared prefix examples fall back to ordinal disambiguation (#1 / #2)
        val prefix1 = "quay\tquay\tnoun\t\t\tThe old wooden ferry is moored at the northern quay."
        val prefix2 = "quay\tquay\tnoun\t\t\tThe old wooden ferry is moored at the southern quay."
        val prefixRes = buildEngine(listOf(prefix1, prefix2)).lookup(DictionaryLookupRequest("quay", "en", "uk"))
        val prefixLabels = DictionaryLookupGuard.formatSenseChipLabels(prefixRes.entries)
        assertEquals(2, prefixLabels.distinct().size)
        assertTrue(prefixLabels[0].endsWith("#1"))
        assertTrue(prefixLabels[1].endsWith("#2"))
    }

    @Test
    fun r608_sourceBadgePersistsAcrossSenseSwitchesAndResetsOnNewLookup() {
        val engine = loadBundledEngine()
        val zamokOffline = engine.lookup(DictionaryLookupRequest("замок", "uk", "en"))
        assertEquals(2, zamokOffline.entries.size)

        // 1. Cached Server Translate badge persists across repeated sense switches
        val zamokServer = zamokOffline.copy(isOfflineLocal = false)
        val cachedTranslateBadge = DictionaryLookupGuard.resolveSourceBadge(
            result = zamokServer,
            explicitBadge = "Server · Translate (cached)",
        )
        var state = DictionaryLookupGuard.DisplayedSenseState(zamokServer, 0, cachedTranslateBadge)
        state = state.switchSense(1)
        assertEquals(1, state.selectedIndex)
        assertEquals("Server · Translate (cached)", state.sourceBadge)
        assertEquals(zamokServer.entries[1], state.result.entries[state.selectedIndex])
        state = state.switchSense(0)
        assertEquals(0, state.selectedIndex)
        assertEquals("Server · Translate (cached)", state.sourceBadge)

        // 2. Preserved local fallback badge persists across sense switches
        val fallbackBadge = DictionaryLookupGuard.resolveSourceBadge(
            result = zamokOffline,
            explicitBadge = "Offline · no server match",
        )
        var fallbackState = DictionaryLookupGuard.DisplayedSenseState(zamokOffline, 0, fallbackBadge)
        fallbackState = fallbackState.switchSense(1)
        assertEquals("Offline · no server match", fallbackState.sourceBadge)
        fallbackState = fallbackState.switchSense(0)
        assertEquals("Offline · no server match", fallbackState.sourceBadge)

        // 3. New ordinary offline lookup clears the previous qualifier
        val resetBadge = DictionaryLookupGuard.resolveSourceBadge(
            result = zamokOffline,
            explicitBadge = null,
        )
        assertEquals("Offline", resetBadge)
    }
}
