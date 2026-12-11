package com.holos.reader.tts

import com.holos.reader.epub.BlockType
import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.epub.InlineLanguageSpan
import com.holos.reader.epub.LocatorResolution
import com.holos.reader.epub.PublicationLocator
import com.holos.reader.epub.PublicationLocatorResolver
import com.holos.reader.epub.TextDirectionHint
import com.holos.reader.g2p.StressDictionaryLookup
import com.holos.reader.g2p.StressLookupResult
import com.holos.reader.g2p.StressVariant
import com.holos.reader.g2p.MorphTag
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.remote.readerNarrationSegments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Narrow mixed-language routing regression fixtures (#223, #200, #228):
 * - Publication, resource, block, and nested inline `xml:lang`/`dir` precedence
 * - Separation of author-supplied language tags from heuristic English detection
 * - Repeated words, punctuation, and monotonic source offsets across adaptive dialogue segments
 * - Manual stress overrides & authored accents across local Holos and `reader-prepared-v1`
 * - Fallback on unavailable/unsupported voices and unsupported language codes
 * - Cold offline locator resolution on mixed-language blocks with repeated words
 */
class MixedLanguageRoutingTest {

    @Test
    fun nestedInlineSpansPreserveVisibleOrderAndExactSourceOffsets() {
        val xhtml = """
            <html xml:lang="uk" dir="ltr"><body>
              <p>Початок <span xml:lang="en">Shadow <span xml:lang="uk">тінь</span> Step</span> — і далі тінь.</p>
            </body></html>
        """.trimIndent()
        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(xhtml)
        assertEquals("uk", chapter.documentLang)
        assertEquals(TextDirectionHint.LTR, chapter.documentDir)
        val block = chapter.blocks.single()

        val detailed = SupertonicLanguageSplitter.splitWithMarkupDetailed(
            text = block.text,
            blockLang = block.lang,
            inlineLangSpans = block.langSpans,
            bookLang = "uk",
            englishPronunciationEnabled = false,
        )

        assertEquals(
            listOf("Початок", "Shadow", "тінь", "Step", "— і далі тінь."),
            detailed.map { it.text },
        )
        assertEquals(listOf("uk", "en", "uk", "en", "uk"), detailed.map { it.lang })
        assertEquals(
            listOf(
                SupertonicLanguageSplitter.LanguageOrigin.BLOCK_MARKUP,
                SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP,
                SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP,
                SupertonicLanguageSplitter.LanguageOrigin.INLINE_MARKUP,
                SupertonicLanguageSplitter.LanguageOrigin.BLOCK_MARKUP,
            ),
            detailed.map { it.origin },
        )
        // Every span's [sourceStart, sourceEnd) must slice back verbatim in visible order.
        var prevEnd = 0
        for (span in detailed) {
            assertTrue("Non-monotonic offset for $span", span.sourceStart >= prevEnd)
            assertEquals(span.text, block.text.substring(span.sourceStart, span.sourceEnd))
            prevEnd = span.sourceEnd
        }
    }

    @Test
    fun authorSuppliedUnsupportedLangFallsBackToBookLangWithoutLeakingIntoHeuristicDetection() {
        // Unsupported author-supplied blockLang "he" inside an English publication ("en") must
        // fall back to bookLang ("en"), not "uk", and keep origin = BLOCK_MARKUP.
        val heInEnBook = SupertonicLanguageSplitter.splitWithMarkupDetailed(
            text = "שלום Shadow Step",
            blockLang = "he",
            bookLang = "en",
            englishPronunciationEnabled = true,
        )
        assertEquals(1, heInEnBook.size)
        assertEquals("en", heInEnBook[0].lang)
        assertEquals(SupertonicLanguageSplitter.LanguageOrigin.BLOCK_MARKUP, heInEnBook[0].origin)
        assertEquals("he", heInEnBook[0].requestedLang)
        assertTrue(heInEnBook[0].usedFallback)

        // Unsupported author-supplied blockLang "he" inside a Ukrainian publication ("uk") falls
        // back to "uk" WITHOUT invoking heuristic English splitting on author-tagged text.
        val heInUkBook = SupertonicLanguageSplitter.splitWithMarkupDetailed(
            text = "שלום Shadow Step",
            blockLang = "he",
            bookLang = "uk",
            englishPronunciationEnabled = true,
        )
        assertEquals(1, heInUkBook.size)
        assertEquals("uk", heInUkBook[0].lang)
        assertEquals(SupertonicLanguageSplitter.LanguageOrigin.BLOCK_MARKUP, heInUkBook[0].origin)
        assertTrue(heInUkBook[0].usedFallback)

        // Unlabelled passage (no blockLang, no bookLang): heuristic detection is strictly marked
        // HEURISTIC_DETECTION when enabled, and stays DEFAULT_FALLBACK when disabled.
        val unlabelledOn = SupertonicLanguageSplitter.splitWithMarkupDetailed(
            text = "Він повторив Shadow Step і знову Shadow Step!",
            blockLang = null,
            bookLang = null,
            englishPronunciationEnabled = true,
        )
        val enDetected = unlabelledOn.filter { it.lang == "en" }
        assertEquals(2, enDetected.size)
        assertTrue(enDetected.all { it.origin == SupertonicLanguageSplitter.LanguageOrigin.HEURISTIC_DETECTION })
        assertTrue(enDetected[1].sourceStart > enDetected[0].sourceEnd)
        assertEquals("Shadow Step", "Він повторив Shadow Step і знову Shadow Step!".substring(enDetected[0].sourceStart, enDetected[0].sourceEnd))
        assertEquals("Shadow Step!", "Він повторив Shadow Step і знову Shadow Step!".substring(enDetected[1].sourceStart, enDetected[1].sourceEnd))

        val unlabelledOff = SupertonicLanguageSplitter.splitWithMarkupDetailed(
            text = "Він повторив Shadow Step і знову Shadow Step!",
            blockLang = null,
            bookLang = null,
            englishPronunciationEnabled = false,
        )
        assertEquals(1, unlabelledOff.size)
        assertEquals("uk", unlabelledOff[0].lang)
        assertEquals(SupertonicLanguageSplitter.LanguageOrigin.DEFAULT_FALLBACK, unlabelledOff[0].origin)
    }

    @Test
    fun adaptiveDialoguePreservesInlineLanguageSpansAndRepeatedWordOffsets() {
        val xhtml = """
            <html xml:lang="uk" dir="ltr"><body>
              <p>— Активуй <span xml:lang="en">Shadow Step</span> зараз! — крикнув він. — Повторюю: <span xml:lang="en">Shadow Step</span>, а не <span xml:lang="en">Blink</span>!</p>
            </body></html>
        """.trimIndent()
        val block = EpubStreamingParser.parseHtmlToRichBlocks(xhtml).single()
        val segments = AdaptiveVoiceRouter.segmentParagraphWithSpans(block.text, block.langSpans)

        assertEquals(3, segments.size)
        assertEquals(VoiceRole.DIALOGUE, segments[0].role)
        assertEquals(VoiceRole.NARRATOR, segments[1].role)
        assertEquals(VoiceRole.DIALOGUE, segments[2].role)

        // Segment 0 carries the first "Shadow Step" inline span.
        assertEquals(1, segments[0].langSpans.size)
        val s0Span = segments[0].langSpans[0]
        assertEquals("en", s0Span.lang)
        assertEquals("Shadow Step", segments[0].text.substring(s0Span.start, s0Span.end))

        // Segment 1 (narrator attribution) has no inline English spans.
        assertTrue(segments[1].langSpans.isEmpty())

        // Segment 2 carries the SECOND "Shadow Step" AND "Blink" with monotonic offsets.
        assertEquals(2, segments[2].langSpans.size)
        assertEquals("Shadow Step", segments[2].text.substring(segments[2].langSpans[0].start, segments[2].langSpans[0].end))
        assertEquals("Blink", segments[2].text.substring(segments[2].langSpans[1].start, segments[2].langSpans[1].end))
        assertTrue(segments[2].sourceStart > segments[1].sourceEnd)

        // Prepared Supertonic spans on Segment 2 keep both English spans untransliterated even with heuristic OFF.
        val preparedSeg2 = HolosSafeSynthesizer.prepareSupertonicSpansForBlock(
            rawText = segments[2].text,
            blockLang = block.lang,
            inlineLangSpans = segments[2].langSpans,
            bookLang = "uk",
            englishPronunciation = false,
        )
        assertTrue(preparedSeg2.any { it.lang == "en" && it.text == "Shadow Step" })
        assertTrue(preparedSeg2.any { it.lang == "en" && it.text == "Blink" })
    }

    @Test
    fun mixedChapterManualStressOverridesAndVoiceFallbackAndColdOfflineLocator() {
        val epub = buildMixedUkEnEpub()
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("uk", meta.language)
            ZipFile(epub).use { zip ->
                val ch = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                assertEquals("uk", ch.documentLang)

                // Manual stress overrides + authored accent preservation on Holos & reader-prepared-v1.
                val overrides = UserStressOverrides().apply {
                    loadFromText("к+ава\nстарий замок=стари+й за+мок")
                }
                val dict = StressDictionaryLookup { word ->
                    if (word == "замок") StressLookupResult.Ambiguous(
                        listOf(
                            StressVariant(intArrayOf(2), intArrayOf(MorphTag.UPOS_NOUN, MorphTag.CASE_NOM)),
                            StressVariant(intArrayOf(4), intArrayOf(MorphTag.UPOS_NOUN, MorphTag.CASE_NOM)),
                        )
                    ) else null
                }
                val stressifier = UkrainianStressifier(dict, overrides)
                val stressBlock = ch.blocks.first { it.text.contains("старий замок") }
                val prepared = readerNarrationSegments(stressBlock.text, maxPoints = 500, stressifier::stressify)
                assertEquals(1, prepared.size)
                assertTrue("Phrase override must apply: ${prepared[0]}", prepared[0].contains("стари́й за́мок"))
                assertTrue("Word override must apply: ${prepared[0]}", prepared[0].contains("ка́ва"))
                assertTrue("Authored acute must survive: ${prepared[0]}", prepared[0].contains("му́дрий"))

                // Unavailable/unsupported voice fallback in AdaptiveVoiceRouter.
                val available = listOf("F1", "M1")
                val missingNarrator = AdaptiveVoiceRouter.resolveVoice(
                    role = VoiceRole.NARRATOR,
                    selectedVoice = "NonExistentVoice_99",
                    adaptiveVoicesEnabled = true,
                    systemVoice = "MissingSysVoice",
                    dialogueVoice = "MissingDlgVoice",
                    availableVoices = available,
                )
                assertEquals("F1", missingNarrator)
                val missingSystem = AdaptiveVoiceRouter.resolveVoice(
                    role = VoiceRole.SYSTEM,
                    selectedVoice = "NonExistentVoice_99",
                    adaptiveVoicesEnabled = true,
                    systemVoice = "MissingSysVoice",
                    dialogueVoice = "MissingDlgVoice",
                    availableVoices = available,
                )
                assertEquals("M1", missingSystem)

                // Cold offline locator on repeated word in mixed-language block.
                val repeatBlock = ch.blocks.first { it.text.contains("Shadow Step") }
                val firstIdx = repeatBlock.text.indexOf("Shadow Step")
                val secondIdx = repeatBlock.text.indexOf("Shadow Step", firstIdx + 1)
                assertTrue("Expected two occurrences of Shadow Step", secondIdx > firstIdx)
                val locator = PublicationLocatorResolver.capture(
                    publicationId = "pub-b14",
                    contentSha256 = "sha-b14",
                    spine = meta.spine,
                    spineIndex = 0,
                    blocks = ch.blocks,
                    blockIndex = repeatBlock.index,
                    startOffset = secondIdx,
                    endOffset = secondIdx + "Shadow Step".length,
                )
                val restored = PublicationLocator.fromJson(locator.toJson())
                assertNotNull(restored)
                val resolved = PublicationLocatorResolver.resolve(restored!!, "pub-b14", "sha-b14", meta.spine) { ch.blocks }
                assertTrue("Expected Exact resolution, got $resolved", resolved is LocatorResolution.Exact)
                val exact = resolved as LocatorResolution.Exact
                assertEquals(secondIdx, exact.startOffset)
                assertEquals("Shadow Step", repeatBlock.text.substring(exact.startOffset, exact.endOffset))
            }
        } finally {
            epub.delete()
        }
    }

    companion object {
        fun buildMixedUkEnEpub(targetFile: File = File.createTempFile("b14-mixed-uk-en-", ".epub")): File {
            val containerXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent()
            val opfXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="uid">urn:uuid:b14-mixed-uk-en</dc:identifier>
                    <dc:title>B14 Mixed UK/EN Routing Fixture</dc:title>
                    <dc:creator>HolosReader QA</dc:creator>
                    <dc:language>uk</dc:language>
                  </metadata>
                  <manifest>
                    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine>
                    <itemref idref="ch1"/>
                    <itemref idref="ch2"/>
                  </spine>
                </package>
            """.trimIndent()
            val ch1Xhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="uk" dir="ltr">
                <body>
                  <h1>Розділ 1: Змішана маршрутизація</h1>
                  <p>— Активуй <span xml:lang="en">Shadow Step</span> зараз! — крикнув він. — Повторюю: <span xml:lang="en">Shadow Step</span> працює, але <span xml:lang="en">Safe <span xml:lang="uk">режим</span> Mode</span> важливіший…</p>
                  <p>Немаркований уривок: Система показала Level Up! Далі — «новий рівень», 15 жовтня, PDF та USB.</p>
                  <p>Біля дороги стояв старий замок, на столі була кава, а му́дрий майстер перевірив замок.</p>
                  <p dir="rtl" lang="he">שלום Shadow Step 42</p>
                </body>
                </html>
            """.trimIndent()
            val ch2Xhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                <body>
                  <h1>Chapter 2: Unlabelled Resource</h1>
                  <p>Unlabelled paragraph inheriting publication language without inline tags.</p>
                </body>
                </html>
            """.trimIndent()
            ZipOutputStream(FileOutputStream(targetFile)).use { zos ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = mimeBytes.size.toLong()
                    crc = CRC32().apply { update(mimeBytes) }.value
                }
                zos.putNextEntry(mimeEntry)
                zos.write(mimeBytes)
                zos.closeEntry()
                fun add(path: String, text: String) {
                    zos.putNextEntry(ZipEntry(path))
                    zos.write(text.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                add("META-INF/container.xml", containerXml)
                add("OEBPS/content.opf", opfXml)
                add("OEBPS/ch1.xhtml", ch1Xhtml)
                add("OEBPS/ch2.xhtml", ch2Xhtml)
            }
            return targetFile
        }
    }
}
