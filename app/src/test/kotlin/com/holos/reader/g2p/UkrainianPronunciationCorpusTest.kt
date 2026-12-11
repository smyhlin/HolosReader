package com.holos.reader.g2p

import com.holos.reader.remote.PreparedStressDecision
import com.holos.reader.remote.PreparedStressPart
import com.holos.reader.remote.PreparedStressProposal
import com.holos.reader.remote.PreparedStressSnapshot
import com.holos.reader.remote.READER_PREPARATION_REVISION
import com.holos.reader.remote.READER_PREPARED_TEXT_MODE
import com.holos.reader.remote.readerNarrationSegments
import com.holos.reader.tts.AudioCacheRecipe
import com.holos.reader.tts.SupertonicLanguageSplitter
import com.holos.reader.tts.VoiceRole
import com.holos.reader.util.BoundedJson
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared versioned Ukrainian pronunciation regression corpus for local Holos and remote
 * reader-prepared-v1 (#228 / Server #37).
 */
class UkrainianPronunciationCorpusTest {

    private val corpus: Map<*, *> by lazy {
        val raw = checkNotNull(javaClass.getResourceAsStream("/uk-pronunciation-corpus-v1.json")) {
            "Missing /uk-pronunciation-corpus-v1.json test resource"
        }.use { it.readBytes().decodeToString() }
        BoundedJson(raw).read()
    }

    private fun List<*>.asMaps(): List<Map<*, *>> = map { it as Map<*, *> }

    private fun Map<*, *>.intField(key: String): Int = (this[key] as BigDecimal).intValueExact()

    private val homographDict = StressDictionaryLookup { word ->
        when (word) {
            "замок" -> StressLookupResult.Ambiguous(
                listOf(
                    StressVariant(intArrayOf(2), intArrayOf(MorphTag.UPOS_NOUN, MorphTag.CASE_NOM)),
                    StressVariant(intArrayOf(4), intArrayOf(MorphTag.UPOS_NOUN, MorphTag.CASE_NOM)),
                )
            )
            else -> null
        }
    }

    @Test
    fun corpusMetadataMatchesPreparedContract() {
        assertEquals("uk-pronunciation-corpus-v1", corpus["schemaVersion"])
        assertEquals(READER_PREPARED_TEXT_MODE, corpus["preparedTextMode"])
        assertEquals(READER_PREPARATION_REVISION, corpus["preparationRevision"])
        assertEquals("CC0-1.0", corpus["license"])
    }

    @Test
    fun normalizationCorpusCoversAllCategoriesCoordinatesAndPreparedIdempotency() {
        val cases = (corpus["normalizationCases"] as List<*>).asMaps()
        val categories = cases.map { it["category"] as String }.toSet()
        for (required in listOf(
            "numbers",
            "date_declensions",
            "signed_decimals",
            "time",
            "currencies",
            "apostrophes",
            "acronyms",
            "authored_accents",
            "literal_plus_vs_stress",
            "alphanumeric_codes",
            "punctuation",
        )) {
            assertTrue("Missing required corpus category: $required", required in categories)
        }

        for (entry in cases) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val range = entry["inputRange"] as Map<*, *>
            val start = range.intField("start")
            val end = range.intField("end")
            val targetSpan = range["targetSpan"] as String
            assertEquals("inputRange mismatch for $id", targetSpan, input.substring(start, end))

            val expectedNorm = entry["expectedNormalized"] as String
            val expectedPrepared = entry["expectedPrepared"] as String
            val actualNorm = UkrainianTextNormalizer.normalize(input)
            assertEquals("local normalize mismatch [$id]: $input", expectedNorm, actualNorm)

            val preparedSegments = readerNarrationSegments(input, maxPoints = 500) { it }
            assertEquals("prepared segments mismatch [$id]: $input", listOf(expectedPrepared), preparedSegments)

            if (entry["expectNoDigits"] == true) {
                assertFalse("prepared text still contains digits [$id]: $preparedSegments",
                    preparedSegments.joinToString(" ").any(Char::isDigit))
            }
            if (entry["expectIdempotent"] == true) {
                // Prepared-path idempotency: a second normalization pass must not alter lexical output.
                val secondPass = UkrainianTextNormalizer.normalize(
                    preparedSegments.single(),
                    ensureTerminalPunctuation = true,
                )
                assertEquals("prepared path not idempotent [$id]", preparedSegments.single(), secondPass)
            }
            val expectedIpa = entry["expectedIpa"] as String
            val actualIpa = UkrainianIpa.transcribe(preparedSegments.single(), monosyllabicAllophones = false)
            assertEquals("IPA parity mismatch [$id]: $expectedPrepared", expectedIpa, actualIpa)
        }
    }

    @Test
    fun englishControlCasesSplitCleanlyForSupertonic() {
        val controls = (corpus["englishControlCases"] as List<*>).asMaps()
        assertTrue(controls.isNotEmpty())
        for (entry in controls) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val expectedEn = (entry["expectedEnSpans"] as List<*>).map { it as String }
            val spans = SupertonicLanguageSplitter.split(input, englishPronunciationEnabled = true)
            val actualEn = spans.filter { it.lang == "en" }.map { it.text }
            assertEquals("English control mismatch [$id]", expectedEn, actualEn)
        }
    }

    @Test
    fun plusAccentControlsVerifyBothFormatsAsExistingBehavior() {
        val controls = (corpus["plusAccentControls"] as List<*>).asMaps()
        assertTrue(controls.size >= 4)
        for (entry in controls) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val expected = entry["expected"] as String
            assertEquals("convertPlusToAcute mismatch [$id]", expected, UserStressOverrides.convertPlusToAcute(input))
        }
    }

    @Test
    fun stressAndOverrideCorpusVerifiesProtectionExactUtf8CoordinatesAndContextualChoice() {
        val cases = (corpus["stressAndOverrideCases"] as List<*>).asMaps()
        assertTrue(cases.isNotEmpty())

        for (entry in cases) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val overridesText = entry["overridesText"] as String
            val contextualWord = entry["contextualWord"] as String?
            val contextualOrdinal = (entry["contextualVowelOrdinal"] as? BigDecimal)?.intValueExact()
            val expectedContains = (entry["expectedContains"] as List<*>).map { it as String }

            val overrides = overridesText.takeIf { it.isNotBlank() }?.let { raw ->
                UserStressOverrides().apply { loadFromText(raw) }
            }
            val resolver = if (contextualWord != null && contextualOrdinal != null) {
                ContextualHomographResolver { ctx, start, end, candidates ->
                    if (ctx.substring(start, end).lowercase() == contextualWord && contextualOrdinal in candidates) {
                        contextualOrdinal
                    } else null
                }
            } else null

            val stressifier = UkrainianStressifier(
                dict = homographDict,
                overrides = overrides,
                neuralAccentor = null,
                contextualResolver = resolver,
            )
            val stressed = stressifier.stressify(input)
            for (needle in expectedContains) {
                assertTrue("stressify [$id] expected '$needle' in '$stressed'", needle in stressed)
            }
            val expectedPreparedWithStress = entry["expectedPreparedWithStress"] as String
            for (needle in expectedContains) {
                assertTrue("expectedPreparedWithStress [$id] missing '$needle'", needle in expectedPreparedWithStress)
            }
            val expectedIpa = entry["expectedIpa"] as String
            assertEquals(
                "stressify IPA parity mismatch [$id]",
                expectedIpa,
                UkrainianIpa.transcribe(expectedPreparedWithStress, monosyllabicAllophones = false),
            )

            // Verify exact UTF-8 byte coordinates & protection policy in PreparedStressSnapshot.
            val snapshot = PreparedStressSnapshot.prepare(
                blockId = 1,
                parts = listOf(PreparedStressPart(VoiceRole.NARRATOR, input)),
                maxPoints = 500,
                stressifier = stressifier,
            )
            val segment = snapshot.segments.single()
            val utf8 = segment.utf8()
            val expectedSpans = (entry["expectedSpans"] as List<*>).asMaps()
            for (exp in expectedSpans) {
                val expectedSurface = exp["surface"] as String
                val expectedOrigin = StressOrigin.valueOf(exp["origin"] as String)
                val matched = segment.spans.firstOrNull { span ->
                    span.source == expectedOrigin &&
                        utf8.decodeToString(span.byteStart, span.byteEnd, throwOnInvalidSequence = true) == expectedSurface
                }
                assertTrue(
                    "Missing span ($expectedOrigin, '$expectedSurface') in [$id]; actual=" +
                        segment.spans.map { "${it.source}:${utf8.decodeToString(it.byteStart, it.byteEnd)}" },
                    matched != null,
                )
                matched!!
                if (expectedOrigin == StressOrigin.AMBIGUOUS_AUTOMATIC) {
                    val expectedAllowed = (exp["allowed"] as List<*>).map { it as String }.toSet()
                    assertEquals("allowed set mismatch [$id]", expectedAllowed, matched.allowed.toSet())
                    val candidate = exp["applyCandidate"] as String
                    val applied = snapshot.validate(
                        PreparedStressProposal(snapshot.digest, 0, matched.byteStart, matched.byteEnd, candidate)
                    ) as PreparedStressDecision.Applied
                    assertEquals(
                        "applied candidate UTF-8 slice mismatch [$id]",
                        candidate,
                        applied.text.encodeToByteArray().decodeToString(matched.byteStart, matched.byteEnd),
                    )
                } else {
                    assertEquals("protected span must have empty allowed list [$id]", emptyList<String>(), matched.allowed)
                    assertSame(
                        "protected span must reject mutation [$id]",
                        PreparedStressDecision.Rejected,
                        snapshot.validate(
                            PreparedStressProposal(snapshot.digest, 0, matched.byteStart, matched.byteEnd, "замо́к")
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun expectedUnsupportedCasesRemainVisibleUntilImplemented() {
        val gaps = (corpus["expectedUnsupportedCases"] as List<*>).asMaps()
        assertTrue(gaps.isNotEmpty())
        for (entry in gaps) {
            val id = entry["id"] as String
            assertEquals("known_gap", entry["status"])
            val input = entry["input"] as String
            val currentBehavior = entry["currentBehavior"] as String
            val desiredFuture = entry["desiredFutureBehavior"] as String
            val actual = UkrainianTextNormalizer.normalize(input)
            assertEquals("Known gap [$id] changed — promote to normalizationCases if fixed!", currentBehavior, actual)
            assertNotEquals("Known gap [$id] already matches desired behavior", desiredFuture, actual)
        }
    }

    @Test
    fun expandsLocativeFloorOrdinalsWithoutAffectingControls() {
        checkBoth("На 3 поверсі кімната 42.", "На третьому поверсі кімната сорок два.")
        checkBoth("на 21 поверсі", "на двадцять першому поверсі")
        checkBoth("3 поверхи", "три поверхи")
        checkBoth("кімната 3", "кімната три")
        checkBoth("на третьому поверсі", "на третьому поверсі")
    }

    @Test
    fun expandsDayMonthCalendarPhrasesAndRejectsInvalidDays() {
        checkBoth("Зустріч 15 жовтня.", "Зустріч п'ятнадцятого жовтня.")
        checkBoth("1 січня", "першого січня")
        checkBoth("21 березня", "двадцять першого березня")
        checkBoth("15 жовтня 2025", "п'ятнадцятого жовтня дві тисячі двадцять п'ятого року")
        checkBoth("15 яблук", "п'ятнадцять яблук")
        checkBoth("32 жовтня", "тридцять два жовтня")
        checkBoth("30 лютого", "тридцять лютого")
    }

    @Test
    fun expandsExpiryMonthYearAndProtectsDecimalsAndVersions() {
        checkBoth(
            "Термін дії до 12.2027.",
            "Термін дії до грудня дві тисячі двадцять сьомого року.",
        )
        checkBoth(
            "Придатний до 01.2028.",
            "Придатний до січня дві тисячі двадцять восьмого року.",
        )
        checkBoth(
            "Термін дії до 15.12.2027.",
            "Термін дії до п'ятнадцятого грудня дві тисячі двадцять сьомого року.",
        )
        checkBoth(
            "Термін дії до 13.2027.",
            "Термін дії до тринадцять цілих дві тисячі двадцять сім десятитисячних.",
        )
        checkBoth(
            "Версія 12.2027.",
            "Версія дванадцять цілих дві тисячі двадцять сім десятитисячних.",
        )
        checkBoth(
            "Довжина 12.2027 м.",
            "Довжина дванадцять цілих дві тисячі двадцять сім десятитисячних м.",
        )
    }

    @Test
    fun preservesAuthoredStressAndUserStressOverrides() {
        assertEquals("ка́ва", UserStressOverrides.convertPlusToAcute("ка+ва"))
        assertEquals("ка́ва", UserStressOverrides.convertPlusToAcute("к+ава"))
        assertEquals("Му́дрого короля.", UkrainianTextNormalizer.normalize("Му+дрого короля."))
        assertEquals("за́мок на горі.", UkrainianTextNormalizer.normalize("за́мок на горі."))
    }

    @Test
    fun bumpsCacheIdentityAndPreparationRevisionForNewNormalization() {
        assertEquals(7, AudioCacheRecipe.CURRENT_RECIPE_VERSION)
        assertEquals("uk-reader-stress-v3", READER_PREPARATION_REVISION)
        val v7 = AudioCacheRecipe(
            recipeVersion = AudioCacheRecipe.CURRENT_RECIPE_VERSION,
            modelId = "holos_fp32",
            selectedVoice = "tetiana",
            adaptiveVoicesEnabled = false,
            speechSpeed = 1.0f,
        )
        val v6 = v7.copy(recipeVersion = 6)
        assertNotEquals(v6.cacheKeyHex(), v7.cacheKeyHex())
        assertTrue(v6.cacheKeyHex().length == 24)
        assertTrue(v7.cacheKeyHex().length == 24)
    }

    @Test
    fun speaksTargetedLatinAbbreviationsInUkrainianHolosPath() {
        checkBoth("Файл PDF через USB.", "Файл пі-ді-еф через ю-ес-бі.")
        checkBoth("Навігатор GPS та AI.", "Навігатор джі-пі-ес та ей-ай.")
    }

    @Test
    fun expandsStandaloneAlphanumericProseCodesWithoutAffectingNegativeControls() {
        // Positive #228 prose cases: local normalize, prepared segments, and idempotence
        val positives = listOf(
            "Калібрований розділ 1 (F0)" to "Калібрований розділ один (е\u0301ф нуль)",
            "Калібрований розділ 4 (F3)" to "Калібрований розділ чотири (е\u0301ф три)",
            "Сектор F0 і F3 готові." to "Сектор е\u0301ф нуль і е\u0301ф три готові.",
            "Блок B2 активний." to "Блок бі\u0301 два активний.",
        )
        for ((input, expected) in positives) {
            checkBoth(input, expected)
            assertEquals("idempotent: $input", expected, UkrainianTextNormalizer.normalize(expected))
        }

        // Verify readerNarrationSegments + PreparedStressSnapshot UTF-8 byte offsets stay exact
        val multi = "Калібрований розділ 1 (F0). Калібрований розділ 4 (F3)."
        val split = readerNarrationSegments(multi, maxPoints = 40) { it }
        assertEquals(
            listOf(
                "Калібрований розділ один (е\u0301ф нуль).",
                "Калібрований розділ чотири (е\u0301ф три).",
            ),
            split,
        )
        val snapshot = PreparedStressSnapshot.prepare(
            blockId = 228,
            parts = listOf(PreparedStressPart(VoiceRole.NARRATOR, "Сектор F0 і F3 готові.")),
            maxPoints = 500,
            stressifier = UkrainianStressifier(dict = homographDict, overrides = null, neuralAccentor = null),
        )
        val segment = snapshot.segments.single()
        assertEquals("Се\u0301ктор е\u0301ф нуль і е\u0301ф три гото\u0301ві.", segment.text)
        val utf8 = segment.utf8()
        val efSpans = segment.spans.filter { span ->
            utf8.decodeToString(span.byteStart, span.byteEnd, throwOnInvalidSequence = true) == "е\u0301ф"
        }
        assertEquals(2, efSpans.size)
        assertTrue(efSpans.all { it.source == StressOrigin.AUTHOR })

        // Negative controls: embedded/longer alphanumeric tokens, URLs, non-digit single letters
        assertEquals("афтри", UkrainianTextNormalizer.normalize("AF3"))
        assertEquals("фтридцять", UkrainianTextNormalizer.normalize("F30"))
        assertEquals("ффд", UkrainianTextNormalizer.normalize("FFD"))
        assertEquals("фсто", UkrainianTextNormalizer.normalize("F100"))
        assertEquals("хттпс://ексампле.орґ/фтри", UkrainianTextNormalizer.normalize("https://example.org/F3"))
        assertEquals("опис (с)", UkrainianTextNormalizer.normalize("опис (S)"))

        // Negative control: voice/model IDs live in metadata recipes and are never prose-normalized
        val recipe = AudioCacheRecipe(
            recipeVersion = AudioCacheRecipe.CURRENT_RECIPE_VERSION,
            modelId = "holos_fp32",
            selectedVoice = "F1",
            adaptiveVoicesEnabled = false,
            speechSpeed = 1.0f,
        )
        assertEquals("holos_fp32", recipe.modelId)
        assertEquals("F1", recipe.selectedVoice)
    }

    @Test
    fun negativeControlCorpusProtectsTokensUrlsAndMetadataIds() {
        val neg = corpus["negativeControlCases"] as Map<*, *>
        val prose = (neg["prose"] as List<*>).asMaps()
        assertTrue(prose.size >= 7)
        for (entry in prose) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val expectedNorm = entry["expectedNormalized"] as String
            val expectedPrepared = entry["expectedPrepared"] as String
            val expectedIpa = entry["expectedIpa"] as String
            assertEquals("negative normalize [$id]", expectedNorm, UkrainianTextNormalizer.normalize(input))
            val segments = readerNarrationSegments(input, maxPoints = 500) { it }
            assertEquals("negative prepared [$id]", listOf(expectedPrepared), segments)
            assertFalse("negative prepared must not contain digits [$id]", segments.single().any(Char::isDigit))
            assertEquals(
                "negative IPA parity [$id]",
                expectedIpa,
                UkrainianIpa.transcribe(segments.single(), monosyllabicAllophones = false),
            )
        }
        val metadataIds = (neg["metadataIds"] as List<*>).map { it as String }
        assertTrue("holos_fp32" in metadataIds && "F1" in metadataIds && "reader-prepared-v1" in metadataIds)
        val recipe = AudioCacheRecipe(
            recipeVersion = AudioCacheRecipe.CURRENT_RECIPE_VERSION,
            modelId = metadataIds[0],
            selectedVoice = metadataIds[1],
            adaptiveVoicesEnabled = false,
            speechSpeed = 1.0f,
        )
        assertEquals("holos_fp32", recipe.modelId)
        assertEquals("F1", recipe.selectedVoice)
    }

    @Test
    fun passageContextCorpusPreservesInitialsAndCombiningStress() {
        val passages = (corpus["passageContextCases"] as List<*>).asMaps()
        assertTrue(passages.size >= 2)
        for (entry in passages) {
            val id = entry["id"] as String
            val input = entry["input"] as String
            val limit = entry.intField("preparedLimit")
            val firstContains = entry["expectedFirstSpanContains"] as String
            val segments = readerNarrationSegments(input, maxPoints = limit) { it }
            assertTrue("passage [$id] produced no segments", segments.isNotEmpty())
            assertTrue(
                "passage [$id] lost expected context '$firstContains' in $segments",
                segments.joinToString(" ").contains(firstContains),
            )
        }
    }

    @Test
    fun stressifierNormalizesAllFourApostropheVariantsAndProtectsBacktickWrappers() {
        val dict = StressDictionaryLookup { word ->
            when (word) {
                "м'ятних" -> StressLookupResult.Unambiguous(intArrayOf(3))
                "слово" -> StressLookupResult.Unambiguous(intArrayOf(3))
                else -> null
            }
        }
        val overrides = UserStressOverrides().apply {
            loadFromText("об'єктів=об'є+ктів")
        }
        val stressifier = UkrainianStressifier(dict = dict, overrides = overrides)

        assertEquals("м'я́тних", stressifier.stressify("м'ятних"))
        assertEquals("м’я́тних", stressifier.stressify("м’ятних"))
        assertEquals("мʼя́тних", stressifier.stressify("мʼятних"))
        assertEquals("м`я́тних", stressifier.stressify("м`ятних"))

        assertEquals("об'є́ктів", stressifier.stressify("об'єктів"))
        assertEquals("об'є́ктів", stressifier.stressify("об’єктів"))
        assertEquals("об'є́ктів", stressifier.stressify("обʼєктів"))
        assertEquals("об'є́ктів", stressifier.stressify("об`єктів"))

        // Leading/trailing markdown backticks must remain outside the matched word
        assertEquals("`сло́во`", stressifier.stressify("`слово`"))
    }

    private fun checkBoth(input: String, expected: String) {
        val local = UkrainianTextNormalizer.normalize(input)
        assertEquals("local: $input", expected, local)
        val expectedPrepared = if (expected.last() in ".?!:-…") expected else "$expected."
        val remote = readerNarrationSegments(input, maxPoints = 500) { it }
        assertEquals("remote segments: $input", listOf(expectedPrepared), remote)
        assertFalse("remote contains digits: $remote", remote.joinToString(" ").any(Char::isDigit))
    }
}
