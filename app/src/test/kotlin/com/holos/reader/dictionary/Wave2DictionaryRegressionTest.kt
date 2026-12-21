package com.holos.reader.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

class Wave2DictionaryRegressionTest {

    private fun buildStarDictPack(
        ifoBody: String,
        entries: List<Pair<String, ByteArray>>,
    ): StarDictPack {
        val dictOut = ByteArrayOutputStream()
        val idxOut = ByteArrayOutputStream()
        val dos = DataOutputStream(idxOut)
        for ((word, payload) in entries) {
            val offset = dictOut.size()
            dictOut.write(payload)
            dos.write(word.toByteArray(StandardCharsets.UTF_8))
            dos.writeByte(0)
            dos.writeInt(offset)
            dos.writeInt(payload.size)
        }
        dos.flush()
        return StarDictPack.parse(
            ByteArrayInputStream(ifoBody.toByteArray(StandardCharsets.UTF_8)),
            ByteArrayInputStream(idxOut.toByteArray()),
            ByteArrayInputStream(dictOut.toByteArray()),
            fallbackId = "test-stardict",
        )
    }

    @Test
    fun r817_decodesStarDictFieldsProperly() {
        // 1. sametypesequence=tm: kæt[NUL]кіт -> кіт
        val tmPayload = "kæt".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0) + "кіт".toByteArray(StandardCharsets.UTF_8)
        val p1 = buildStarDictPack(
            "StarDict's dict ifo file\nversion=2.4.2\nwordcount=1\nbookname=English-Ukrainian\nsametypesequence=tm\n",
            listOf("cat" to tmPayload),
        )
        assertEquals("кіт", p1.lookupExact("cat").single().translation)

        // 2. sametypesequence omitted: inline 'm' + кіт + [NUL] -> кіт
        val inlinePayload = byteArrayOf('m'.code.toByte()) + "кіт".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0)
        val p2 = buildStarDictPack(
            "StarDict's dict ifo file\nversion=2.4.2\nwordcount=1\nbookname=English-Ukrainian\n",
            listOf("cat" to inlinePayload),
        )
        assertEquals("кіт", p2.lookupExact("cat").single().translation)

        // 3. sametypesequence=m with angle brackets preserved verbatim
        val plainAngle = "a < b and c > d".toByteArray(StandardCharsets.UTF_8)
        val p3 = buildStarDictPack(
            "StarDict's dict ifo file\nversion=2.4.2\nwordcount=1\nbookname=English-Ukrainian\nsametypesequence=m\n",
            listOf("cat" to plainAngle),
        )
        assertEquals("a < b and c > d", p3.lookupExact("cat").single().translation)

        // 4. sametypesequence=h strips HTML tags
        val htmlPayload = "<b>кіт</b>".toByteArray(StandardCharsets.UTF_8)
        val p4 = buildStarDictPack(
            "StarDict's dict ifo file\nversion=2.4.2\nwordcount=1\nbookname=English-Ukrainian\nsametypesequence=h\n",
            listOf("cat" to htmlPayload),
        )
        assertEquals("кіт", p4.lookupExact("cat").single().translation)
    }

    @Test
    fun r818_infersStarDictLanguagePairWithSpacesAndUnicodeDashes() {
        assertEquals("en" to "uk", StarDictPack.inferLangPair("English-Ukrainian"))
        assertEquals("en" to "uk", StarDictPack.inferLangPair("English - Ukrainian"))
        assertEquals("en" to "uk", StarDictPack.inferLangPair("English–Ukrainian"))
        assertEquals("en" to "uk", StarDictPack.inferLangPair("en — uk"))
        assertEquals("uk" to "en", StarDictPack.inferLangPair("Ukrainian - English"))
        assertEquals("uk" to "en", StarDictPack.inferLangPair("Ukrainian–English"))
    }

    @Test
    fun r833_extractWordsKeepsCurlyApostrophesWholeAndExcludesOuterQuotes() {
        val words = UkrainianMorphology.extractWords("м\u2018яч сім\u2018я м\u201Bяч м\u2019яч \u2018м\u2019яч\u2019")
        assertEquals(listOf("м\u2018яч", "сім\u2018я", "м\u201Bяч", "м\u2019яч", "м\u2019яч"), words.map { it.raw })
    }

    @Test
    fun r834_preservesSupplementaryPlaneLettersInLookupAndExtraction() {
        val tsv = "# id: ja-en-test\n# source_lang: ja\n# target_lang: en\n" +
            "田\t田\tnoun\tfield\trice field\n" +
            "\uD842\uDFB7田\t\uD842\uDFB7田\tproper noun\tsurname\tYoshida\n" +
            "\uD842\uDFB7\t\uD842\uDFB7\tnoun\tfortune\tgood luck\n"
        val pack = HdictPack.parse(ByteArrayInputStream(tsv.toByteArray(StandardCharsets.UTF_8)))
        val engine = LocalDictionaryEngine(listOf(pack))

        val rYoshida = engine.lookup(DictionaryLookupRequest("\uD842\uDFB7田", "ja", "en"))
        assertEquals(DictionaryLookupStatus.FOUND, rYoshida.status)
        assertEquals("Yoshida", rYoshida.entries.single().translation)

        val rTa = engine.lookup(DictionaryLookupRequest("田", "ja", "en"))
        assertEquals(DictionaryLookupStatus.FOUND, rTa.status)
        assertEquals("rice field", rTa.entries.single().translation)

        val rYoshi = engine.lookup(DictionaryLookupRequest("\uD842\uDFB7", "ja", "en"))
        assertEquals(DictionaryLookupStatus.FOUND, rYoshi.status)
        assertEquals("good luck", rYoshi.entries.single().translation)

        val w1 = UkrainianMorphology.extractWords("\uD842\uDFB7田").single()
        assertEquals(0, w1.startOffset)
        assertEquals(3, w1.endOffset)
        val w2 = UkrainianMorphology.extractWords("\uD842\uDFB7").single()
        assertEquals(0, w2.startOffset)
        assertEquals(2, w2.endOffset)
    }

    @Test
    fun r857_stripsUtf8BomBeforeFirstHdictHeader() {
        val raw = "\uFEFF# source_lang: en\r\n# target_lang: uk\r\n# id: books\r\n" +
            "breakwater\tbreakwater\tnoun\tCoastal barrier\tхвилелом\r\n"
        val pack = HdictPack.parse(ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)))
        assertEquals("en", pack.metadata.sourceLang)
        assertEquals("uk", pack.metadata.targetLang)
        assertEquals("books", pack.metadata.id)
        val engine = LocalDictionaryEngine(listOf(pack))
        val res = engine.lookup(DictionaryLookupRequest("breakwater", "en", "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, res.status)
        assertEquals("хвилелом", res.entries.single().translation)
    }

    @Test
    fun r867_matchesAllCapsGreekFinalSigma() {
        val raw = "# source_lang: el\n# target_lang: uk\nφως\tφως\tnoun\tlight\tсвітло\nσωμα\tσωμα\tnoun\tbody\tтіло\n"
        val pack = HdictPack.parse(ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)))
        val engine = LocalDictionaryEngine(listOf(pack))
        for (q in listOf("φως", "Φως", "ΦΩΣ")) {
            val res = engine.lookup(DictionaryLookupRequest(q, "el", "uk"))
            assertEquals("Expected FOUND for $q", DictionaryLookupStatus.FOUND, res.status)
            assertEquals("світло", res.entries.single().translation)
        }
        assertEquals("σωμα", UkrainianMorphology.normalizeForLookup("ΣΩΜΑ"))
    }

    @Test
    fun s197_and_s200_offlineParityForQuotedPunctAndEnglishStems() {
        val raw = "# source_lang: en\n# target_lang: uk\n" +
            "book\tbook\tnoun\tprinted work\tкни́га\n" +
            "hop\thop\tverb\tjump\tстрибати\n" +
            "hope\thope\tverb\texpect\tсподіватися\n" +
            "car\tcar\tnoun\tvehicle\tавтомобіль\n" +
            "care\tcare\tverb\tbe concerned\tдбати\n" +
            "read\tread\tverb\tread\tчитати\n" +
            "call\tcall\tverb\tphone\tтелефонувати\n"
        val pack = HdictPack.parse(ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)))
        val engine = LocalDictionaryEngine(listOf(pack))

        assertEquals("book", UkrainianMorphology.normalizeForLookup("\u2018book.\u2019"))
        assertEquals("замо\u0301к", UkrainianMorphology.normalizeForStressedComparison("\u2018замо\u0301к!\u2019"))

        assertEquals("hope", engine.lookup(DictionaryLookupRequest("hoping", "en", "uk")).entries.first().lemma)
        assertEquals("hope", engine.lookup(DictionaryLookupRequest("hoped", "en", "uk")).entries.first().lemma)
        assertEquals("hop", engine.lookup(DictionaryLookupRequest("hopping", "en", "uk")).entries.first().lemma)
        assertEquals("hop", engine.lookup(DictionaryLookupRequest("hopped", "en", "uk")).entries.first().lemma)
        assertEquals("care", engine.lookup(DictionaryLookupRequest("caring", "en", "uk")).entries.first().lemma)
        assertEquals("care", engine.lookup(DictionaryLookupRequest("cared", "en", "uk")).entries.first().lemma)
        assertEquals("read", engine.lookup(DictionaryLookupRequest("reading", "en", "uk")).entries.first().lemma)
        assertEquals("call", engine.lookup(DictionaryLookupRequest("calling", "en", "uk")).entries.first().lemma)
        assertEquals("call", engine.lookup(DictionaryLookupRequest("called", "en", "uk")).entries.first().lemma)
    }

    @Test
    fun r872_preservesExactStressedLookupRowWithOnlyStressAndPos() {
        val json = """
            {
              "status": "found",
              "source_id": "srv-uk",
              "source_version": "v1",
              "returned_matches": 2,
              "total_matches": 2,
              "entries": [
                {"lemma": "замок", "headword": "замок", "stressed": "за\u0301мок", "pos": "іменник", "definition": "", "translation": "", "example": ""},
                {"lemma": "замок", "headword": "замок", "stressed": "замо\u0301к", "pos": "іменник", "definition": "Пристрій для замикання.", "translation": "lock", "example": ""}
              ]
            }
        """.trimIndent()
        val lookupDisc = ServerLookupDisclosure(
            providerOrigin = "https://example.test",
            providerLabel = "Test",
            selectedTextToSend = "за\u0301мок",
            approvedContextToSend = null,
            sourceLang = "uk",
            targetLang = "en",
            externalThirdPartyTransfer = false,
            mode = DictionaryLookupMode.LOOKUP,
        )
        val parsed = OptionalServerDictionaryClient.parseServerResponse(json, lookupDisc, "Test", 0)!!
        assertEquals(2, parsed.result.entries.size)
        assertEquals("за\u0301мок", parsed.result.entries[0].stressedHeadword)
        assertEquals("іменник", parsed.result.entries[0].partOfSpeech)

        val translateDisc = lookupDisc.copy(mode = DictionaryLookupMode.TRANSLATE)
        val parsedTr = OptionalServerDictionaryClient.parseServerResponse(json, translateDisc, "Test", 0)!!
        assertEquals(1, parsedTr.result.entries.size)
        assertEquals("lock", parsedTr.result.entries[0].translation)
    }
}
