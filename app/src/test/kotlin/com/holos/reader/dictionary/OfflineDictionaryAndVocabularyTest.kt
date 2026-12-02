package com.holos.reader.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

class OfflineDictionaryAndVocabularyTest {

    private fun loadBundledEngine(): LocalDictionaryEngine {
        val assetsDir = File("src/main/assets/dictionaries")
        val ukEn = File(assetsDir, "holos_uk_en_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        val enUk = File(assetsDir, "holos_en_uk_cc0.hdict").inputStream().use { HdictPack.parse(it) }
        return LocalDictionaryEngine(listOf(ukEn, enUk))
    }

    @Test
    fun ukApostrophesStressMarksAndInflectionsResolveOffline() {
        val engine = loadBundledEngine()

        // Apostrophe variants + inflection: м’ячем -> м'яч
        val ball = engine.lookup(DictionaryLookupRequest("м’ячем", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, ball.status)
        assertTrue(ball.isOfflineLocal)
        assertEquals("м'яч", ball.entries.first().lemma)
        assertTrue(ball.entries.first().translation.contains("ball", ignoreCase = true))

        // Modifier letter apostrophe + inflection: сімʼєю -> сім'я
        val family = engine.lookup(DictionaryLookupRequest("сімʼєю", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, family.status)
        assertEquals("сім'я", family.entries.first().lemma)
        assertTrue(family.entries.first().translation.contains("family", ignoreCase = true))

        // Stress mark + inflection: кни́жками -> книжка
        val book = engine.lookup(DictionaryLookupRequest("кни́жками", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, book.status)
        assertEquals("книжка", book.entries.first().lemma)
        assertTrue(book.entries.first().translation.contains("book", ignoreCase = true))

        // Verb past tense + stress mark: чита́ла -> читати
        val read = engine.lookup(DictionaryLookupRequest("чита́ла", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, read.status)
        assertEquals("читати", read.entries.first().lemma)
        assertTrue(read.entries.first().translation.contains("to read", ignoreCase = true))

        // Stem alternation: столом -> стіл
        val table = engine.lookup(DictionaryLookupRequest("столом", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, table.status)
        assertEquals("стіл", table.entries.first().lemma)
    }

    @Test
    fun ambiguousLemmasAndStressDisambiguationSurfaceAlternatives() {
        val engine = loadBundledEngine()

        // Ambiguous inflected form `коси` -> `коса` (braid/scythe) AND `косити` (to mow)
        val kosy = engine.lookup(DictionaryLookupRequest("коси", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, kosy.status)
        val lemmas = kosy.entries.map { it.lemma }.toSet()
        assertTrue("Expected коса in $lemmas", "коса" in lemmas)
        assertTrue("Expected косити in $lemmas", "косити" in lemmas)
        assertTrue(kosy.alternatives.size >= 2)

        // Homographs `замок`: castle vs lock
        val zamok = engine.lookup(DictionaryLookupRequest("замок", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.AMBIGUOUS, zamok.status)
        assertEquals(2, zamok.entries.size)

        // Explicit stress mark prioritizes matching homograph first
        val zamokLock = engine.lookup(DictionaryLookupRequest("замо́к", sourceLang = "uk", targetLang = "en"))
        assertEquals("замо́к", zamokLock.entries.first().stressedHeadword)
        assertTrue(zamokLock.entries.first().translation.contains("lock", ignoreCase = true))

        val zamokCastle = engine.lookup(DictionaryLookupRequest("за́мок", sourceLang = "uk", targetLang = "en"))
        assertEquals("за́мок", zamokCastle.entries.first().stressedHeadword)
        assertTrue(zamokCastle.entries.first().translation.contains("castle", ignoreCase = true))
    }

    @Test
    fun bilingualDirectionAndMissingPackBehaviorAreReadableAndOffline() {
        val engine = loadBundledEngine()

        // EN -> UK licensed CC0 fixture
        val enToUk = engine.lookup(DictionaryLookupRequest("shadows", sourceLang = "en", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, enToUk.status)
        assertEquals("en", enToUk.resolvedSourceLang)
        assertEquals("uk", enToUk.targetLang)
        assertTrue(enToUk.entries.first().translation.contains("тінь"))
        assertTrue(enToUk.entries.first().packLicense.contains("CC0"))

        // Missing pack (uk -> de)
        val missing = engine.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "de", preferBilingual = true))
        assertEquals(DictionaryLookupStatus.MISSING_DICTIONARY, missing.status)
        assertTrue(missing.entries.isEmpty())
        assertNotNull(missing.missingPackMessage)
        assertTrue(missing.missingPackMessage!!.contains("UK → DE"))
        assertTrue(missing.missingPackMessage!!.contains("StarDict"))
    }

    @Test
    fun starDictBinaryAndGzippedPacksParseAndLookup() {
        val dictText1 = "fortress; castle (StarDict fixture)"
        val dictText2 = "ball (StarDict fixture)"
        val b1 = dictText1.toByteArray(StandardCharsets.UTF_8)
        val b2 = dictText2.toByteArray(StandardCharsets.UTF_8)
        val dictBytes = b1 + b2

        val idxOut = ByteArrayOutputStream()
        DataOutputStream(idxOut).use { dos ->
            dos.write("за́мок".toByteArray(StandardCharsets.UTF_8))
            dos.writeByte(0)
            dos.writeInt(0)
            dos.writeInt(b1.size)

            dos.write("м’яч".toByteArray(StandardCharsets.UTF_8))
            dos.writeByte(0)
            dos.writeInt(b1.size)
            dos.writeInt(b2.size)
        }

        val ifo = """
            StarDict's dict ifo file
            version=2.4.2
            bookname=Ukrainian-English StarDict Test
            wordcount=2
            idxfilesize=${idxOut.size()}
            sametypesequence=m
            license=CC0-1.0
        """.trimIndent()

        // Test uncompressed .dict
        val pack = StarDictPack.parse(
            ByteArrayInputStream(ifo.toByteArray(StandardCharsets.UTF_8)),
            ByteArrayInputStream(idxOut.toByteArray()),
            ByteArrayInputStream(dictBytes),
            fallbackId = "stardict-test",
        )
        val engine = LocalDictionaryEngine(listOf(pack))
        val res = engine.lookup(DictionaryLookupRequest("м'ячем", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, res.status)
        assertTrue(res.entries.first().definition.contains("StarDict fixture"))

        // Test gzipped .dict.dz via directory loader
        val tmpDir = java.nio.file.Files.createTempDirectory("stardict_dz_test").toFile()
        try {
            File(tmpDir, "uk_en.ifo").writeText(ifo, StandardCharsets.UTF_8)
            File(tmpDir, "uk_en.idx").writeBytes(idxOut.toByteArray())
            val gzOut = ByteArrayOutputStream()
            GZIPOutputStream(gzOut).use { it.write(dictBytes) }
            File(tmpDir, "uk_en.dict.dz").writeBytes(gzOut.toByteArray())

            val loaded = StarDictPack.loadFromDirectory(tmpDir)
            assertEquals(1, loaded.size)
            val dzRes = LocalDictionaryEngine(loaded).lookup(DictionaryLookupRequest("замок", sourceLang = "uk", targetLang = "en"))
            assertEquals(DictionaryLookupStatus.FOUND, dzRes.status)
            assertTrue(dzRes.entries.first().definition.contains("fortress"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun vocabularyExportFormatsMarkdownAndCsvWithContextAndLocation() {
        val entries = listOf(
            VocabularyEntry(
                id = 1L,
                bookId = "book-1",
                editionKey = "sha-1",
                surfaceForm = "м’ячем",
                lemma = "м'яч",
                stressedForm = "м'яч",
                definition = "Пружна куляста іграшка.",
                translation = "ball",
                sourceLang = "uk",
                targetLang = "en",
                dictionaryName = "Holos CC0",
                contextSnippet = "Хлопці грали м’ячем на подвір’ї.",
                spineIndex = 2,
                blockIndex = 4,
                reviewCount = 2,
                mastered = true,
            )
        )
        val md = VocabularyExporter.toMarkdown("Літопис", entries)
        assertTrue(md.contains("## м'яч"))
        assertTrue(md.contains("Ch. 3, ¶ 5"))
        assertTrue(md.contains("ball"))
        assertTrue(md.contains("Mastered"))

        val csv = VocabularyExporter.toCsv(entries)
        assertTrue(csv.contains("surface_form,lemma,stressed_form"))
        assertTrue(csv.contains("м’ячем,м'яч,м'яч,uk,en,ball"))
    }

    @Test
    fun optionalServerLookupIsOptInDisclosedAndFallsBackToLocal() {
        val engine = loadBundledEngine()
        val req = DictionaryLookupRequest("книжками", sourceLang = "uk", targetLang = "en")

        // 1. Disabled by default -> returns Disabled with local fallback, zero network
        val disabled = OptionalServerDictionaryClient.lookupWithFallback(
            config = OptionalServerLookupConfig(enabled = false, baseOrigin = "http://127.0.0.1:1"),
            request = req,
            localEngine = engine,
            userConfirmedDisclosure = false,
        )
        assertTrue(disabled is ServerLookupOutcome.Disabled)
        assertEquals("книжка", (disabled as ServerLookupOutcome.Disabled).fallback.entries.first().lemma)

        // 2. Disclosure explicitly shows exact word and external transfer status
        val disc = OptionalServerDictionaryClient.buildDisclosure(
            OptionalServerLookupConfig(enabled = true, baseOrigin = "http://127.0.0.1:9999", allowExternalProviderTransfer = false),
            req,
            approvedContext = null,
        )
        assertTrue(disc.summaryText().contains("книжками"))
        assertTrue(disc.summaryText().contains("Disabled"))
        assertFalse(disc.externalThirdPartyTransfer)

        // 3. Cancellation returns Cancelled with local fallback
        val cancelled = OptionalServerDictionaryClient.lookupWithFallback(
            config = OptionalServerLookupConfig(enabled = true, baseOrigin = "http://127.0.0.1:9999"),
            request = req,
            localEngine = engine,
            userConfirmedDisclosure = true,
            cancelled = AtomicBoolean(true),
        )
        assertTrue(cancelled is ServerLookupOutcome.Cancelled)
        assertEquals("книжка", (cancelled as ServerLookupOutcome.Cancelled).fallback.entries.first().lemma)

        // 4. Local mock server returning HTTP 501 Unsupported -> falls back to local dictionary
        ServerSocket(0).use { ss ->
            val t = Thread {
                ss.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 501 Not Implemented\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                }
            }
            t.start()
            val outcome = OptionalServerDictionaryClient.lookupWithFallback(
                config = OptionalServerLookupConfig(enabled = true, baseOrigin = "http://127.0.0.1:${ss.localPort}"),
                request = req,
                localEngine = engine,
                userConfirmedDisclosure = true,
            )
            t.join(2000)
            assertTrue("Expected Unsupported, got $outcome", outcome is ServerLookupOutcome.Unsupported)
            assertEquals("книжка", (outcome as ServerLookupOutcome.Unsupported).fallback.entries.first().lemma)
        }
    }

    @Test
    fun dictionaryAndGlossaryCodeNeverLogsPrivatePassages() {
        val dirs = listOf(
            File("src/main/kotlin/com/holos/reader/dictionary"),
            File("src/main/kotlin/com/holos/reader/glossary"),
        )
        for (dir in dirs) {
            dir.listFiles { f -> f.extension == "kt" }?.forEach { file ->
                val text = file.readText(StandardCharsets.UTF_8)
                assertFalse("Found android.util.Log in ${file.name}", text.contains("android.util.Log"))
                assertFalse("Found Log.d/i/w/e in ${file.name}", Regex("\\bLog\\.[diwev]\\(").containsMatchIn(text))
            }
        }
    }
}
