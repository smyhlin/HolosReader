package com.holos.reader.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InterruptedIOException
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

class RtfImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun cp1251Hex(text: String): String {
        val bytes = text.toByteArray(Charset.forName("windows-1251"))
        return buildString {
            for (raw in bytes) {
                val b = raw.toInt() and 0xFF
                if (b in 0x20..0x7E && b != '\\'.code && b != '{'.code && b != '}'.code) {
                    append(b.toChar())
                } else {
                    append("\\'%02x".format(b))
                }
            }
        }
    }

    private fun sampleUkrainianCp1251Rtf(): ByteArray {
        val rtf = buildString {
            append("""{\rtf1\ansi\ansicpg1251\deff0""")
            append("""{\fonttbl{\f0\fnil\fcharset204 Georgia;}{\f1\fnil\fcharset0 Arial;}}""")
            append("""{\colortbl ;\red0\green0\blue0;\red128\green0\blue0;}""")
            append("""{\stylesheet{\s0 Normal;}{\s1 Heading 1;}}""")
            append("""{\*\generator HolosReader Test Suite;}""")
            append("""{\header Header text that must be skipped}""")
            append("""{\footer Footer text that must be skipped}""")
            append("""{\pict\pngblip 89504e470d0a1a0a0000000d49484452}""")
            append("""{\info{\title ${cp1251Hex("Карпатський щоденник")}}{\author ${cp1251Hex("Олена Коваленко")}}}""")
            append("""\pard\plain ${cp1251Hex("Розділ 1. Ранковий туман")}\par""")
            append("""\pard\plain ${cp1251Hex("Реве та стогне ")}{\b ${cp1251Hex("Дніпр широкий")}}${cp1251Hex(", а ")}{\i ${cp1251Hex("сердитий вітер")}}${cp1251Hex(" завива.")}\par""")
            append("""\pard\plain ${cp1251Hex("Стилі: ")}{\ul ${cp1251Hex("підкреслення")}}, {\strike ${cp1251Hex("закреслення")}}, H{\sub 2}O, x{\super 2}.\par""")
            append("""\pard\plain ${cp1251Hex("Розділ 2. Гірський перевал")}\par""")
            append("""\pard\plain ${cp1251Hex("Унікальний маркер пошуку: сріблястий потік і зоряне небо.")}\par""")
            append("""\pard\plain ${cp1251Hex("Епілог")}\par""")
            append("""\pard\plain ${cp1251Hex("Фінальний абзац книги зберігає порядок читання.")}\par""")
            append("}")
        }
        return rtf.toByteArray(Charsets.US_ASCII)
    }

    @Test
    fun ukrainianCp1251_parsesChaptersStylesMetadataAnchorsAndPreservesSource() {
        val rawBytes = sampleUkrainianCp1251Rtf()
        val rtfFile = tempFolder.newFile("karpaty.rtf").apply { writeBytes(rawBytes) }
        val outEpub = tempFolder.newFile("karpaty.epub")

        val prepared = BookImportRegistry.prepareStagedFile(
            stagedRawFile = rtfFile,
            rawSha256 = "ignored-for-rtf",
            displayName = "karpaty.rtf",
            packagedEpubTarget = outEpub,
        )
        assertEquals(BookImportRegistry.Format.RTF, prepared.format)
        assertTrue(prepared.ownsEpubFile)
        assertEquals("karpaty", prepared.displayTitleFallback)

        val meta = EpubStreamingParser.parsePackage(outEpub)
        assertEquals("Карпатський щоденник", meta.title)
        assertEquals("Олена Коваленко", meta.author)
        assertEquals("uk", meta.language)
        assertEquals(3, meta.spine.size)
        assertEquals(3, meta.toc.size)
        assertEquals("Розділ 1. Ранковий туман", meta.toc[0].title)
        assertEquals("Розділ 2. Гірський перевал", meta.toc[1].title)
        assertEquals("Епілог", meta.toc[2].title)

        ZipFile(outEpub).use { zip ->
            val savedSource = EpubStreamingParser.extractEntryBytes(zip, RtfImporter.SOURCE_ENTRY_PATH)
            assertArrayEquals(rawBytes, savedSource)

            val metaBytes = EpubStreamingParser.extractEntryBytes(zip, RtfImporter.SOURCE_META_ENTRY_PATH)
            assertNotNull(metaBytes)
            val metaJson = String(metaBytes!!, Charsets.UTF_8)
            assertTrue(metaJson.contains(""""sourceFormat":"rtf""""))
            assertTrue(metaJson.contains(""""charset":"windows-1251""""))
            assertTrue(metaJson.contains(""""codePage":1251"""))
            assertTrue(metaJson.contains("fonttbl"))
            assertTrue(metaJson.contains("colortbl"))
            assertTrue(metaJson.contains("stylesheet"))
            assertTrue(metaJson.contains("pict"))

            val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
            assertTrue(ch0.anchorToBlock.containsKey("ch-1"))
            assertTrue(ch0.anchorToBlock.containsKey("p-1"))
            assertTrue(ch0.anchorToBlock.containsKey("p-2"))

            val p1 = ch0.blocks[ch0.anchorToBlock["p-1"]!!]
            assertTrue(p1.text.contains("Реве та стогне Дніпр широкий, а сердитий вітер завива."))
            assertTrue(p1.spans.any { it.style == SpanStyle.BOLD && p1.text.substring(it.start, it.end) == "Дніпр широкий" })
            assertTrue(p1.spans.any { it.style == SpanStyle.ITALIC && p1.text.substring(it.start, it.end) == "сердитий вітер" })

            val p2 = ch0.blocks[ch0.anchorToBlock["p-2"]!!]
            assertTrue(p2.spans.any { it.style == SpanStyle.UNDERLINE && p2.text.substring(it.start, it.end) == "підкреслення" })
            assertTrue(p2.spans.any { it.style == SpanStyle.STRIKE && p2.text.substring(it.start, it.end) == "закреслення" })
            assertTrue(p2.spans.any { it.style == SpanStyle.SUB && p2.text.substring(it.start, it.end) == "2" })
            assertTrue(p2.spans.any { it.style == SpanStyle.SUP && p2.text.substring(it.start, it.end) == "2" })

            val allText = meta.spine.joinToString("\n") { sp ->
                EpubStreamingParser.parseChapterWithAnchors(zip, sp).blocks.joinToString("\n") { it.text }
            }
            assertFalse(allText.contains("Georgia"))
            assertFalse(allText.contains("89504e47"))
            assertFalse(allText.contains("HolosReader Test Suite"))
            assertFalse(allText.contains("Header text that must be skipped"))
            assertFalse(allText.contains("Footer text that must be skipped"))

            val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
            assertTrue(ch1.blocks.any { it.text.contains("сріблястий потік") })
        }
    }

    @Test
    fun unicodeEscapesWithUcFallbacksAndSurrogatePairs_decodeCleanly() {
        val rtf = (
            """{\rtf1\ansi\ansicpg1252\deff0""" +
                """\pard\plain Default: \u1050?\u1080?\u1111?\u1074?.\par""" +
                """\pard\plain {\uc2 TwoFallback: \u1055\'3f\'3f\u1088\'3f\'3f\u1080\'3f\'3f\u1074\'3f\'3f\u1110\'3f\'3f\u1090\'3f\'3f} """ +
                """and {\uc0 ZeroFallback: \u1059\u1082\u1088\u1072\u1111\u1085\u1072}.\par""" +
                """\pard\plain Surrogate: \u-10179?\u-8696? \ldblquote hi\rdblquote \emdash ok.\par}"""
            ).toByteArray(Charsets.US_ASCII)

        val parsed = RtfImporter.parseRtf(rtf)
        assertEquals(3, parsed.paragraphs.size)
        assertEquals("Default: Київ.", parsed.paragraphs[0].plainText)
        assertEquals("TwoFallback: Привіт and ZeroFallback: Україна.", parsed.paragraphs[1].plainText)
        assertEquals("Surrogate: \uD83D\uDE08 \u201Chi\u201D\u2014ok.", parsed.paragraphs[2].plainText)
    }

    @Test
    fun nestedGroupsAndPlainReset_preserveExactStyleBoundaries() {
        val rtf = (
            """{\rtf1\ansi\ansicpg1252\deff0""" +
                """\pard Plain {\b bold {\i boldItalic {\ul allThree} backBI} backB} {\b\i\plain resetPlain}.\par}"""
            ).toByteArray(Charsets.US_ASCII)

        val parsed = RtfImporter.parseRtf(rtf)
        assertEquals(1, parsed.paragraphs.size)
        val runs = parsed.paragraphs[0].runs
        assertEquals("Plain bold boldItalic allThree backBI backB resetPlain.", parsed.paragraphs[0].plainText)

        assertTrue(runs.any { it.text.trim() == "bold" && it.style.bold && !it.style.italic && !it.style.underline })
        assertTrue(runs.any { it.text.trim() == "boldItalic" && it.style.bold && it.style.italic && !it.style.underline })
        assertTrue(runs.any { it.text.trim() == "allThree" && it.style.bold && it.style.italic && it.style.underline })
        assertTrue(runs.any { it.text.trim() == "backBI" && it.style.bold && it.style.italic && !it.style.underline })
        assertTrue(runs.any { it.text.trim() == "backB" && it.style.bold && !it.style.italic })
        assertTrue(runs.any { it.text.contains("resetPlain") && !it.style.bold && !it.style.italic })
    }

    @Test
    fun skippedPictWithBinPayload_doesNotCorruptBraceDepth() {
        val rtf = (
            """{\rtf1\ansi\ansicpg1252""" +
                """{\pict\bin5 }{{{}\pard\plain Body after binary pict.\par}"""
            ).toByteArray(Charsets.US_ASCII)
        // Note: {\pict\bin5 }{{{} -> bin5 consumes "}{{{}" (5 bytes) then "}" closes pict!
        val validBinRtf = (
            """{\rtf1\ansi\ansicpg1252""" +
                """{\pict\bin5 }{{{}}""" +
                """\pard\plain Body after binary pict.\par}"""
            ).toByteArray(Charsets.US_ASCII)

        val parsed = RtfImporter.parseRtf(validBinRtf)
        assertEquals(1, parsed.paragraphs.size)
        assertEquals("Body after binary pict.", parsed.paragraphs[0].plainText)
        assertTrue(parsed.skippedDestinations.contains("pict"))
        // Ensure the unclosed version fails with truncated error
        try {
            RtfImporter.parseRtf(rtf)
            fail("Expected truncated error for unclosed pict")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("truncated", ignoreCase = true))
        }
    }

    @Test
    fun packagingIsByteForByteDeterministic() {
        val rawBytes = sampleUkrainianCp1251Rtf()
        val rtfFile = tempFolder.newFile("det.rtf").apply { writeBytes(rawBytes) }
        val source = RtfImporter.readRawRtfFile(rtfFile)
        val out1 = tempFolder.newFile("det1.epub")
        val out2 = tempFolder.newFile("det2.epub")

        val res1 = RtfImporter.packageToEpub(source, "det.rtf", out1)
        val res2 = RtfImporter.packageToEpub(source, "det.rtf", out2)

        assertEquals(res1.sourceSha256, res2.sourceSha256)
        assertArrayEquals(out1.readBytes(), out2.readBytes())
    }

    @Test
    fun rejectsUnsupportedEncodingsTruncatedInputSizeLimitAndDeepNesting() {
        // Unsupported \ansicpg
        try {
            RtfImporter.parseRtf("""{\rtf1\ansi\ansicpg99999 Hello.\par}""".toByteArray(Charsets.US_ASCII))
            fail("Expected unsupported encoding error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("Unsupported RTF encoding", ignoreCase = true))
        }

        // Unsupported \mac
        try {
            RtfImporter.parseRtf("""{\rtf1\mac Hello.\par}""".toByteArray(Charsets.US_ASCII))
            fail("Expected unsupported mac encoding error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("Unsupported RTF encoding", ignoreCase = true))
        }

        // Truncated unclosed group
        try {
            RtfImporter.parseRtf("""{\rtf1\ansi {\b Truncated text""".toByteArray(Charsets.US_ASCII))
            fail("Expected truncated error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("truncated", ignoreCase = true))
        }

        // Truncated hex escape
        try {
            RtfImporter.parseRtf("""{\rtf1\ansi \'a}""".toByteArray(Charsets.US_ASCII))
            fail("Expected invalid/truncated hex escape error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("hex escape", ignoreCase = true))
        }

        // Size limit
        val payload = """{\rtf1\ansi ${"A".repeat(2048)}\par}""".toByteArray(Charsets.US_ASCII)
        try {
            RtfImporter.parseRtf(payload, maxBytes = 512L)
            fail("Expected size limit error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("limit", ignoreCase = true))
        }

        // Deep nesting limit
        val deep = """{\rtf1\ansi """ + "{".repeat(RtfImporter.MAX_GROUP_DEPTH + 5) + "x" + "}".repeat(RtfImporter.MAX_GROUP_DEPTH + 5) + "}"
        try {
            RtfImporter.parseRtf(deep.toByteArray(Charsets.US_ASCII))
            fail("Expected nesting depth error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("nesting depth", ignoreCase = true))
        }

        // Non-RTF payload
        try {
            RtfImporter.parseRtf("Plain text without RTF header".toByteArray(Charsets.UTF_8))
            fail("Expected invalid header error")
        } catch (e: RtfImportException) {
            assertTrue(e.message!!.contains("not a valid RTF", ignoreCase = true))
        }
    }

    @Test
    fun previewAndCancellation_workCleanlyWithoutWritingFiles() {
        val largeRtf = buildString {
            append("""{\rtf1\ansi\ansicpg1252\deff0{\fonttbl{\f0 Arial;}}""")
            repeat(80) { i ->
                append("""\pard Paragraph $i with enough text to span multiple cancel checkpoints in the parser loop.\par""")
            }
            append("}")
        }.toByteArray(Charsets.US_ASCII)
        val file = tempFolder.newFile("preview.rtf").apply { writeBytes(largeRtf) }
        val source = RtfImporter.readRawRtfFile(file)

        val preview = RtfImporter.preview(source, "preview.rtf")
        assertEquals("preview", preview.title)
        assertEquals("windows-1252", preview.charsetName)
        assertEquals(80, preview.paragraphCount)
        assertEquals(5, preview.sampleParagraphs.size)
        assertTrue(preview.skippedDestinations.contains("fonttbl"))

        // Cooperative cancellation mid-parse
        val checks = AtomicInteger(0)
        try {
            RtfImporter.preview(source, "preview.rtf", isCancelled = { checks.incrementAndGet() >= 2 })
            fail("Expected InterruptedIOException on cancelled preview")
        } catch (_: InterruptedIOException) {
            assertTrue(checks.get() >= 2)
        }
    }

    @Test
    fun bookImportRegistry_detectsRtfByExtensionAndMagicHeader() {
        val raw = """{\rtf1\ansi Hello world.\par}""".toByteArray(Charsets.US_ASCII)
        val noExt = tempFolder.newFile("unknown_upload").apply { writeBytes(raw) }
        assertEquals(BookImportRegistry.Format.RTF, BookImportRegistry.detectFormat(noExt, "unknown_upload"))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("story.rtf", null))
        assertTrue(BookImportRegistry.isSupportedFolderImportFile("doc", "application/rtf"))
        assertEquals("story", BookImportRegistry.stripKnownExtension("story.rtf"))
    }
}
