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

    @Test
    fun canonicallyEquivalentUnicodeMatchesInBothDirectionsWhileKeepingDistinctions() {
        val ukEnText = listOf(
            "# id: unicode-uk-en",
            "# source_lang: uk",
            "# target_lang: en",
            "поїзд\tпо́їзд\tіменник\tЗалізничний потяг.\ttrain\t",
            "мо\u0456\u0308\tмо\u0456\u0308\tзайменник\tНалежні мені.\tmy\t",
            "м'яч\tм'яч\tіменник\tКуля.\tball\t",
            "замок\tза\u0301мок\tіменник\tУкріплена споруда.\tcastle\t",
            "замок\tзамо\u0301к\tіменник\tПристрій для замикання.\tlock\t",
        ).joinToString("\n")
        val deUkText = listOf(
            "# id: unicode-de-uk",
            "# source_lang: de",
            "# target_lang: uk",
            "schön\tschön\tAdjektiv\tАнґенеем.\tгарний\t",
        ).joinToString("\n")

        val engine = LocalDictionaryEngine(
            listOf(
                HdictPack.parse(ByteArrayInputStream(ukEnText.toByteArray(StandardCharsets.UTF_8)), "unicode-uk-en"),
                HdictPack.parse(ByteArrayInputStream(deUkText.toByteArray(StandardCharsets.UTF_8)), "unicode-de-uk"),
            ),
        )

        // 1. NFC pack headword + NFD query (`ї` decomposed as `і` + U+0308)
        val nfdTrain = "по\u0456\u0308зд"
        val ukNfc = engine.lookup(DictionaryLookupRequest("поїзд", sourceLang = "uk", targetLang = "en"))
        val ukNfd = engine.lookup(DictionaryLookupRequest(nfdTrain, sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, ukNfc.status)
        assertEquals(DictionaryLookupStatus.FOUND, ukNfd.status)
        assertEquals("train", ukNfd.entries.single().translation)
        assertEquals(nfdTrain, ukNfd.query)
        assertEquals("поїзд", ukNfd.normalizedQuery)

        // 2. German NFC pack headword + NFD query (`ö` decomposed as `o` + U+0308)
        val nfdSchon = "scho\u0308n"
        val deNfc = engine.lookup(DictionaryLookupRequest("schön", sourceLang = "de", targetLang = "uk"))
        val deNfd = engine.lookup(DictionaryLookupRequest(nfdSchon, sourceLang = "de", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, deNfc.status)
        assertEquals(DictionaryLookupStatus.FOUND, deNfd.status)
        assertEquals("гарний", deNfd.entries.single().translation)
        assertEquals(nfdSchon, deNfd.query)

        // 3. NFD pack headword (`мої` ending in combining diaeresis) + NFC query
        val revRes = engine.lookup(DictionaryLookupRequest("мої", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, revRes.status)
        assertEquals("my", revRes.entries.single().translation)

        // 4. Lexical distinctions remain intact (`ї`/`і`, `ö`/`o`)
        assertEquals(DictionaryLookupStatus.NOT_FOUND, engine.lookup(DictionaryLookupRequest("поізд", sourceLang = "uk", targetLang = "en")).status)
        assertEquals(DictionaryLookupStatus.NOT_FOUND, engine.lookup(DictionaryLookupRequest("schon", sourceLang = "de", targetLang = "uk")).status)

        // 5. Apostrophes, outer punctuation, and stressed homograph ranking with NFD
        val quotedNfd = engine.lookup(DictionaryLookupRequest("«$nfdTrain»", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, quotedNfd.status)
        assertEquals("train", quotedNfd.entries.single().translation)
        assertEquals("«$nfdTrain»", quotedNfd.query)
        assertEquals(
            "ball",
            engine.lookup(DictionaryLookupRequest("«м’я\u0301ч»", sourceLang = "uk", targetLang = "en")).entries.single().translation,
        )
        val castle = engine.lookup(DictionaryLookupRequest("за\u0301мок", sourceLang = "uk", targetLang = "en"))
        assertEquals("castle", castle.entries.first().translation)
        val lock = engine.lookup(DictionaryLookupRequest("замо\u0301к", sourceLang = "uk", targetLang = "en"))
        assertEquals("lock", lock.entries.first().translation)

        // 6. Paragraph word extraction keeps decomposed combining marks attached to the word
        val extracted = UkrainianMorphology.extractWords("Він бачив $nfdTrain на вокзалі.")
        assertTrue(extracted.any { it.raw == nfdTrain })
    }

    @Test
    fun r597_singleLetterHeadwordsResolveOfflineWhilePreservingTwoCharStemFloor() {
        val ukEnText = listOf(
            "# id: r597-uk-en",
            "# source_lang: uk",
            "# target_lang: en",
            "я\tя\tpron\tfirst person\tI",
            "і\tі\tconj\tconjunction\tand",
            "ми\tми\tpron\tfirst plural\twe",
        ).joinToString("\n")
        val enUkText = listOf(
            "# id: r597-en-uk",
            "# source_lang: en",
            "# target_lang: uk",
            "I\tI\tpron\tfirst person\tя",
            "a\ta\tart\tindefinite article\tодин",
            "we\twe\tpron\tfirst plural\tми",
        ).joinToString("\n")

        val engine = LocalDictionaryEngine(
            listOf(
                HdictPack.parse(ByteArrayInputStream(ukEnText.toByteArray(StandardCharsets.UTF_8)), "r597-uk-en"),
                HdictPack.parse(ByteArrayInputStream(enUkText.toByteArray(StandardCharsets.UTF_8)), "r597-en-uk"),
            ),
        )

        // UK -> EN: single-letter exact, uppercase, surrounding punctuation, and two-letter control
        val yaUpper = engine.lookup(DictionaryLookupRequest("Я", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, yaUpper.status)
        assertEquals("I", yaUpper.entries.single().translation)
        assertEquals(UkrainianMorphology.MatchKind.EXACT, yaUpper.entries.single().matchKind)

        val yaPunct = engine.lookup(DictionaryLookupRequest("«Я»", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, yaPunct.status)
        assertEquals("I", yaPunct.entries.single().translation)
        assertEquals(UkrainianMorphology.MatchKind.NORMALIZED, yaPunct.entries.single().matchKind)

        val conjI = engine.lookup(DictionaryLookupRequest("і,", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, conjI.status)
        assertEquals("and", conjI.entries.single().translation)

        val myCtrl = engine.lookup(DictionaryLookupRequest("ми.", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, myCtrl.status)
        assertEquals("we", myCtrl.entries.single().translation)

        // EN -> UK: single-letter I, a, and two-letter control we
        val enI = engine.lookup(DictionaryLookupRequest("I", sourceLang = "en", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, enI.status)
        assertEquals("я", enI.entries.single().translation)

        val enA = engine.lookup(DictionaryLookupRequest("(A)", sourceLang = "en", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, enA.status)
        assertEquals("один", enA.entries.single().translation)

        val enWe = engine.lookup(DictionaryLookupRequest("we", sourceLang = "en", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, enWe.status)
        assertEquals("ми", enWe.entries.single().translation)

        // Empty and punctuation-only queries yield no matches
        assertEquals(DictionaryLookupStatus.NOT_FOUND, engine.lookup(DictionaryLookupRequest("", sourceLang = "uk", targetLang = "en")).status)
        assertEquals(DictionaryLookupStatus.NOT_FOUND, engine.lookup(DictionaryLookupRequest("...«»!", sourceLang = "uk", targetLang = "en")).status)
        assertTrue(UkrainianMorphology.candidateLemmas("...").isEmpty())

        // Longer words must NOT acquire spurious one-letter stems
        val longerUkCandidates = UkrainianMorphology.candidateLemmas("ми")
        assertTrue(longerUkCandidates.all { it.lemma.length >= 2 })
        val longerEnCandidates = UkrainianMorphology.candidateLemmas("as")
        assertTrue(longerEnCandidates.all { it.lemma.length >= 2 })

        // Word extraction on "Я і ми." preserves single-letter chips
        val extracted = UkrainianMorphology.extractWords("Я і ми.").map { it.raw }
        assertEquals(listOf("Я", "і", "ми"), extracted)
    }

    @Test
    fun r641_preservesTrailingDevanagariVowelSignsInHdictStarDictAndOfflineFallback() {
        val fullHdict = listOf(
            "# id: r641-hi-en",
            "# source_lang: hi",
            "# target_lang: en",
            "कल\tकल\tadv\tTime word.\ttomorrow",
            "कला\tकला\tnoun\tCreative work.\tart",
            "कली\tकली\tnoun\tUnopened flower.\tbud",
            "कमल\tकमल\tnoun\tWater flower.\tlotus",
        ).joinToString("\n")
        val fullEngine = LocalDictionaryEngine(
            listOf(HdictPack.parse(ByteArrayInputStream(fullHdict.toByteArray(StandardCharsets.UTF_8)), "r641-hi-en")),
        )

        // 1. Exact lookups keep unmarked and vowel-signed headwords distinct
        val art = fullEngine.lookup(DictionaryLookupRequest("कला", sourceLang = "hi", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, art.status)
        assertEquals("कला", art.entries.single().headword)
        assertEquals("art", art.entries.single().translation)

        val bud = fullEngine.lookup(DictionaryLookupRequest("कली", sourceLang = "hi", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, bud.status)
        assertEquals("कली", bud.entries.single().headword)
        assertEquals("bud", bud.entries.single().translation)

        val tomorrow = fullEngine.lookup(DictionaryLookupRequest("कल", sourceLang = "hi", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, tomorrow.status)
        assertEquals("कल", tomorrow.entries.single().headword)
        assertEquals("tomorrow", tomorrow.entries.single().translation)

        val lotus = fullEngine.lookup(DictionaryLookupRequest("कमल", sourceLang = "hi", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, lotus.status)
        assertEquals("lotus", lotus.entries.single().translation)

        // 2. Outer punctuation (including Devanagari danda) is trimmed without stripping vowel signs
        val punctArt = fullEngine.lookup(DictionaryLookupRequest("«कला»।", sourceLang = "hi", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, punctArt.status)
        assertEquals("art", punctArt.entries.single().translation)
        assertEquals("कला", punctArt.normalizedQuery)

        // Lone orphan combining/spacing mark normalizes to empty
        assertEquals("", UkrainianMorphology.normalizeForLookup("\u093E"))

        // 3. Absent marked variants remain NOT_FOUND instead of colliding with unmarked कल
        val unmarkedOnlyHdict = listOf(
            "# id: r641-hi-en-unmarked",
            "# source_lang: hi",
            "# target_lang: en",
            "कल\tकल\tadv\tTime word.\ttomorrow",
            "कमल\tकमल\tnoun\tWater flower.\tlotus",
        ).joinToString("\n")
        val unmarkedEngine = LocalDictionaryEngine(
            listOf(HdictPack.parse(ByteArrayInputStream(unmarkedOnlyHdict.toByteArray(StandardCharsets.UTF_8)), "r641-hi-en-unmarked")),
        )
        assertEquals(DictionaryLookupStatus.NOT_FOUND, unmarkedEngine.lookup(DictionaryLookupRequest("कला", "hi", "en")).status)
        assertEquals(DictionaryLookupStatus.NOT_FOUND, unmarkedEngine.lookup(DictionaryLookupRequest("कली", "hi", "en")).status)
        assertEquals("tomorrow", unmarkedEngine.lookup(DictionaryLookupRequest("कल", "hi", "en")).entries.single().translation)

        // 4. StarDict directory reload preserves vowel-signed headwords identically
        val d1 = "tomorrow".toByteArray(StandardCharsets.UTF_8)
        val d2 = "art".toByteArray(StandardCharsets.UTF_8)
        val d3 = "bud".toByteArray(StandardCharsets.UTF_8)
        val dictBytes = d1 + d2 + d3
        val idxOut = ByteArrayOutputStream()
        DataOutputStream(idxOut).use { dos ->
            dos.write("कल".toByteArray(StandardCharsets.UTF_8)); dos.writeByte(0); dos.writeInt(0); dos.writeInt(d1.size)
            dos.write("कला".toByteArray(StandardCharsets.UTF_8)); dos.writeByte(0); dos.writeInt(d1.size); dos.writeInt(d2.size)
            dos.write("कली".toByteArray(StandardCharsets.UTF_8)); dos.writeByte(0); dos.writeInt(d1.size + d2.size); dos.writeInt(d3.size)
        }
        val ifo = """
            StarDict's dict ifo file
            version=2.4.2
            bookname=Hindi-English StarDict Test
            sourcelang=hi
            targetlang=en
            wordcount=3
            idxfilesize=${idxOut.size()}
            sametypesequence=m
        """.trimIndent()
        val tmpDir = java.nio.file.Files.createTempDirectory("r641_stardict").toFile()
        try {
            File(tmpDir, "hi_en.ifo").writeText(ifo, StandardCharsets.UTF_8)
            File(tmpDir, "hi_en.idx").writeBytes(idxOut.toByteArray())
            File(tmpDir, "hi_en.dict").writeBytes(dictBytes)
            val sdEngine = LocalDictionaryEngine(StarDictPack.loadFromDirectory(tmpDir))
            assertEquals("art", sdEngine.lookup(DictionaryLookupRequest("कला", "hi", "en")).entries.single().definition)
            assertEquals("bud", sdEngine.lookup(DictionaryLookupRequest("कली", "hi", "en")).entries.single().definition)
            assertEquals("tomorrow", sdEngine.lookup(DictionaryLookupRequest("कल", "hi", "en")).entries.single().definition)
        } finally {
            tmpDir.deleteRecursively()
        }

        // 5. Offline fallback path from OptionalServerDictionaryClient reuses the corrected matcher
        val fallbackOutcome = OptionalServerDictionaryClient.lookupWithFallback(
            config = OptionalServerLookupConfig(enabled = false),
            request = DictionaryLookupRequest("कली", sourceLang = "hi", targetLang = "en"),
            localEngine = fullEngine,
            userConfirmedDisclosure = false,
        ) as ServerLookupOutcome.Disabled
        assertEquals(DictionaryLookupStatus.FOUND, fallbackOutcome.fallback.status)
        assertEquals("bud", fallbackOutcome.fallback.entries.single().translation)

        // 6. Paragraph word extraction keeps Devanagari vowel signs attached
        val extracted = UkrainianMorphology.extractWords("यह कला और कली है।").map { it.raw }
        assertTrue("Expected कला in $extracted", "कला" in extracted)
        assertTrue("Expected कली in $extracted", "कली" in extracted)

        // 7. Existing Ukrainian stress, apostrophe, and NFC normalization remain intact
        assertEquals("м'яч", UkrainianMorphology.normalizeForLookup("«м’я\u0301ч»"))
        assertEquals("поїзд", UkrainianMorphology.normalizeForLookup("по\u0456\u0308зд"))
        assertEquals("за\u0301мок", UkrainianMorphology.normalizeForStressedComparison("«за\u0301мок»"))
    }

    @Test
    fun r642_vocabularyPersistsExampleIndependentlyOfDefinitionAndBookContextInReviewAndExports() {
        val hdict = listOf(
            "# id: quay-example-only",
            "# name: Quay Pack",
            "# source_lang: en",
            "# target_lang: en",
            "quay\tquay\tnoun\t\t\tThe ferry is at the quay.",
            "wharf\twharf\tnoun\tA platform built along the water.\t\tThe ship is by the wharf.",
        ).joinToString("\n")
        val engine = LocalDictionaryEngine(
            listOf(HdictPack.parse(ByteArrayInputStream(hdict.toByteArray(StandardCharsets.UTF_8)), "quay-example-only")),
        )

        val quayHit = engine.lookup(DictionaryLookupRequest("quay", sourceLang = "en", targetLang = "en")).entries.single()
        val exampleOnlyCard = VocabularyEntry(
            id = 10L,
            bookId = "book-quay",
            editionKey = "ed-1",
            surfaceForm = "quay",
            lemma = quayHit.lemma,
            stressedForm = quayHit.stressedHeadword,
            definition = quayHit.definition,
            translation = quayHit.translation,
            example = quayHit.example,
            sourceLang = quayHit.sourceLang,
            targetLang = quayHit.targetLang,
            dictionaryName = quayHit.packName,
            contextSnippet = "I saw the quay at noon.",
            spineIndex = 1,
            blockIndex = 3,
            reviewCount = 2,
            mastered = true,
        )

        // 1. Example-only review card shows labeled dictionary example AND book context separately
        val exOnlyReview = com.holos.reader.ui.VocabularyReviewDialog.formatReviewCardText(
            item = exampleOnlyCard,
            exampleLabel = "Example",
            contextLabel = "Context",
        )
        assertEquals(null, exOnlyReview.definitionText)
        assertEquals("Example: The ferry is at the quay.", exOnlyReview.exampleText)
        assertEquals("Context: I saw the quay at noon.", exOnlyReview.contextText)

        // 2. Definition + example card keeps all three fields distinct
        val wharfHit = engine.lookup(DictionaryLookupRequest("wharf", sourceLang = "en", targetLang = "en")).entries.single()
        val defPlusExCard = exampleOnlyCard.copy(
            id = 11L,
            surfaceForm = "wharf",
            lemma = wharfHit.lemma,
            stressedForm = wharfHit.stressedHeadword,
            definition = wharfHit.definition,
            example = wharfHit.example,
            contextSnippet = "We walked past the wharf.",
        )
        val defPlusExReview = com.holos.reader.ui.VocabularyReviewDialog.formatReviewCardText(
            item = defPlusExCard,
            exampleLabel = "Example",
            contextLabel = "Context",
        )
        assertEquals("A platform built along the water.", defPlusExReview.definitionText)
        assertEquals("Example: The ship is by the wharf.", defPlusExReview.exampleText)
        assertEquals("Context: We walked past the wharf.", defPlusExReview.contextText)

        // 3. Ordinary card without example leaves NO empty example label in review or Markdown
        val noExCard = exampleOnlyCard.copy(
            id = 12L,
            definition = "A landing place.",
            translation = "причал",
            example = "",
        )
        val noExReview = com.holos.reader.ui.VocabularyReviewDialog.formatReviewCardText(
            item = noExCard,
            exampleLabel = "Example",
            contextLabel = "Context",
        )
        assertEquals("A landing place.", noExReview.definitionText)
        assertEquals(null, noExReview.exampleText)
        assertFalse(VocabularyExporter.toMarkdown("Harbor", listOf(noExCard)).contains("**Example:**"))

        // 4. Markdown and CSV exports preserve both dictionary example and book context in distinct roles
        val md = VocabularyExporter.toMarkdown("Harbor", listOf(exampleOnlyCard))
        assertTrue("Markdown should contain labeled example", md.contains("- **Example:** The ferry is at the quay."))
        assertTrue("Markdown should preserve book context quote", md.contains("> I saw the quay at noon."))
        assertFalse("Empty definition should not emit empty Definition bullet", md.contains("**Definition:**"))

        val csv = VocabularyExporter.toCsv(listOf(exampleOnlyCard))
        val csvLines = csv.trim().lines()
        assertTrue("CSV header should include example column", csvLines[0].contains(",definition,example,context_snippet,"))
        assertTrue("CSV row should place example and context in separate columns", csvLines[1].contains(",,The ferry is at the quay.,I saw the quay at noon.,"))

        // 5. Sense key preserves re-save identity (mastery/review count) while distinguishing different examples
        val resavedSame = exampleOnlyCard.copy(contextSnippet = "Another paragraph with quay.", blockIndex = 9)
        val differentExample = exampleOnlyCard.copy(example = "We walked along the quay.")
        assertEquals(VocabularyStore.senseKey(exampleOnlyCard), VocabularyStore.senseKey(resavedSame))
        assertFalse(VocabularyStore.senseKey(exampleOnlyCard) == VocabularyStore.senseKey(differentExample))
    }

    @Test
    fun r755_respectsSelectedSourceLanguageForMorphology() {
        val esCandidates = UkrainianMorphology.candidateLemmas("martes", "es").map { it.lemma }
        assertEquals(listOf("martes"), esCandidates)
        assertTrue(UkrainianMorphology.candidateLemmas("dogs", "en").map { it.lemma }.contains("dog"))
        assertTrue(UkrainianMorphology.candidateLemmas("dogs", "auto").map { it.lemma }.contains("dog"))
        assertTrue(UkrainianMorphology.candidateLemmas("столи", "uk").map { it.lemma }.contains("стіл"))
    }
}
