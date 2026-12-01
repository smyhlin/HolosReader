package com.holos.reader.epub

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TxtImportException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Structured plain-text (`.txt`) parser & deterministic EPUB 3 packager (#202).
 *
 * - Enforces safe file-size ([MAX_TXT_BYTES]), line-count ([MAX_LINES]), paragraph-length
 *   ([MAX_PARAGRAPH_CHARS]), and chapter-count ([MAX_CHAPTERS]) bounds.
 * - Detects UTF-8 (with/without BOM), UTF-16LE/BE (BOM), Windows-1251, KOI8-U, and CP1252
 *   (plus optional explicit [charsetOverride]), rejecting empty or binary/corrupt payloads.
 * - Performs blank-line paragraphing (with single-newline fallback), conservative chapter-heading
 *   detection with TOC generation, and single-chapter fallback when no headings are detected.
 * - Preserves unmodified original `.txt` bytes inside [SOURCE_ENTRY_PATH] and records stable
 *   paragraph/line anchors (`id="p-N"` + `data-line="L"`).
 */
object TxtImporter {

    const val MAX_TXT_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_LINES: Int = 500_000
    const val MAX_PARAGRAPH_CHARS: Int = 16_384
    const val MAX_CHAPTERS: Int = 2_000

    const val SOURCE_ENTRY_PATH = "META-INF/holos-source.txt"
    const val SOURCE_META_ENTRY_PATH = "META-INF/holos-source-meta.json"

    private const val DETECTION_SAMPLE_BYTES = 65_536

    private val SUPPORTED_ENCODINGS = mapOf(
        "utf-8" to "UTF-8",
        "utf8" to "UTF-8",
        "utf-16" to "UTF-16",
        "utf-16le" to "UTF-16LE",
        "utf-16be" to "UTF-16BE",
        "windows-1251" to "windows-1251",
        "cp1251" to "windows-1251",
        "win-1251" to "windows-1251",
        "win1251" to "windows-1251",
        "windows-1252" to "windows-1252",
        "cp1252" to "windows-1252",
        "win-1252" to "windows-1252",
        "win1252" to "windows-1252",
        "koi8-u" to "KOI8-U",
        "koi8-r" to "KOI8-R",
        "iso-8859-1" to "ISO-8859-1",
        "latin1" to "ISO-8859-1",
        "us-ascii" to "US-ASCII",
        "ascii" to "US-ASCII",
    )

    private val LEGACY_CANDIDATES = listOf("windows-1251", "KOI8-U", "windows-1252")

    private val RE_SCENE_BREAK = Regex("""^(?:\*\s*){3,}$|^(?:-\s*){3,}$|^(?:=\s*){3,}$|^(?:~\s*){3,}$""")

    private val WORD_NUMBERS = listOf(
        // Ukrainian
        "перший", "другий", "третій", "четвертий", "п'ятий", "п’ятий",
        "шостий", "сьомий", "восьмий", "дев'ятий", "дев’ятий", "десятий",
        "одинадцятий", "дванадцятий",
        "перша", "друга", "третя", "четверта", "п'ята", "п’ята",
        "шоста", "сьома", "восьма", "дев'ята", "дев’ята", "десята",
        // Russian
        "первый", "второй", "третий", "четвёртый", "четвертый", "пятый",
        "шестой", "седьмой", "восьмой", "девятый", "десятый",
        "первая", "вторая", "третья", "четвёртая", "четвертая", "пятая",
        "шестая", "седьмая", "восьмая", "девятая", "десятая",
        // English
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "first", "second", "third", "fourth", "fifth",
        "sixth", "seventh", "eighth", "ninth", "tenth",
    ).joinToString("|")

    private val RE_NUMBERED_HEADING = Regex(
        """^(?:розділ|глава|частина|книга|том|пісня|дія|сцена|chapter|part|book|section|act|scene|canto)\s+(?:\d{1,4}|[IVXLCDM]{1,7}|$WORD_NUMBERS)(?:(?:\s*[:.\-–—]\s*|\s+).{0,80})?$""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val RE_STRUCTURAL_HEADING = Regex(
        """^(?:пролог|епілог|передмова|післямова|вступ|висновок|примітки|додаток|эпилог|предисловие|послесловие|введение|заключение|примечания|приложение|prologue|epilogue|preface|foreword|introduction|afterword|conclusion|appendix|interlude|notes)(?:\s*[:.\-–—]\s*.{0,60})?$""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val RE_ROMAN_HEADING = Regex("""^([IVXLCDM]{1,7})\.?$""")

    private val RE_WS = Regex("""[ \t]+""")

    private val COMMON_CYRILLIC_FREQ = setOf(
        'о', 'а', 'е', 'и', 'н', 'т', 'і', 'в', 'р', 'с', 'л', 'к', 'м', 'д', 'п', 'у', 'я',
    )

    private val UKRAINIAN_SPECIFIC = setOf('і', 'ї', 'є', 'ґ', 'І', 'Ї', 'Є', 'Ґ')

    private val SMART_PUNCT_1252 = setOf(
        '\u2018', '\u2019', '\u201C', '\u201D', '\u2014', '\u2013', '\u2026',
        '\u00AB', '\u00BB', '\u20AC', '\u00A3', '\u00A9', '\u00B0', '\u00AE', '\u2122',
    )

    private val UNCOMMON_1252_IN_PROSE = setOf(
        'ð', 'þ', 'Ð', 'Þ', '×', '÷', '¤', '¦', '¬', '¶', 'µ', '¹', '²', '³', '¼', '½', '¾',
    )

    data class ExtractedTxtSource(
        val rawBytes: ByteArray,
        val sourceSha256: String,
    )

    data class DecodedTxt(
        val text: String,
        val charsetName: String,
        val hadBom: Boolean,
    )

    data class PackagedTxtResult(
        val sourceSha256: String,
        val charsetName: String,
        val title: String,
        val language: String,
        val chapterCount: Int,
        val lineCount: Int,
        val paragraphCount: Int,
    )

    private sealed class TextBlock(val startLine: Int) {
        class Heading(val title: String, startLine: Int) : TextBlock(startLine)
        class Paragraph(val text: String, startLine: Int) : TextBlock(startLine)
        class SceneBreak(startLine: Int) : TextBlock(startLine)
    }

    private data class ChapterSpec(
        val id: String,
        val href: String,
        val title: String,
        val anchorId: String,
        val bodyHtml: String,
    )

    fun readRawTxtFile(file: File): ExtractedTxtSource {
        if (!file.exists() || !file.isFile) {
            throw TxtImportException("Text file does not exist.")
        }
        val len = file.length()
        if (len > MAX_TXT_BYTES) {
            throw TxtImportException(
                "Text file exceeds the ${MAX_TXT_BYTES / (1024 * 1024)} MB limit.",
            )
        }
        if (len <= 0L) {
            throw TxtImportException("Text file is empty.")
        }
        val raw = file.readBytes()
        if (raw.isEmpty()) {
            throw TxtImportException("Text file is empty.")
        }
        return ExtractedTxtSource(
            rawBytes = raw,
            sourceSha256 = sha256Hex(raw),
        )
    }

    /**
     * Decodes raw text bytes using an explicit [charsetOverride] (if supplied) or automatic
     * detection across UTF-8 (with/without BOM), UTF-16LE/BE BOM, Windows-1251, KOI8-U, and CP1252.
     */
    fun decodeBytes(rawBytes: ByteArray, charsetOverride: String? = null): DecodedTxt {
        if (rawBytes.isEmpty()) {
            throw TxtImportException("Text file is empty.")
        }
        if (rawBytes.size.toLong() > MAX_TXT_BYTES) {
            throw TxtImportException(
                "Text file exceeds the ${MAX_TXT_BYTES / (1024 * 1024)} MB limit.",
            )
        }

        if (!charsetOverride.isNullOrBlank()) {
            val canonical = resolveCharsetName(charsetOverride)
                ?: throw TxtImportException("Unsupported text encoding: $charsetOverride")
            return decodeWithExplicitCharset(rawBytes, canonical)
        }

        // 1. Check BOMs (UTF-32 rejected cleanly before UTF-16LE check)
        if (rawBytes.size >= 4 &&
            (
                (rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte() && rawBytes[2] == 0x00.toByte() && rawBytes[3] == 0x00.toByte()) ||
                    (rawBytes[0] == 0x00.toByte() && rawBytes[1] == 0x00.toByte() && rawBytes[2] == 0xFE.toByte() && rawBytes[3] == 0xFF.toByte())
                )
        ) {
            throw TxtImportException("Unsupported UTF-32 text encoding.")
        }

        if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() &&
            rawBytes[1] == 0xBB.toByte() &&
            rawBytes[2] == 0xBF.toByte()
        ) {
            val text = decodeStrict(rawBytes, 3, rawBytes.size - 3, Charsets.UTF_8)
                ?: throw TxtImportException("Text file has UTF-8 BOM but contains invalid UTF-8 bytes.")
            validateDecodedText(text)
            return DecodedTxt(text = text, charsetName = "UTF-8", hadBom = true)
        }

        if (rawBytes.size >= 2 &&
            rawBytes[0] == 0xFF.toByte() &&
            rawBytes[1] == 0xFE.toByte()
        ) {
            val payloadLen = rawBytes.size - 2
            if (payloadLen % 2 != 0) {
                throw TxtImportException("Malformed UTF-16LE text file (odd byte count).")
            }
            val text = decodeStrict(rawBytes, 2, payloadLen, Charsets.UTF_16LE)
                ?: throw TxtImportException("Malformed UTF-16LE text file.")
            validateDecodedText(text)
            return DecodedTxt(text = text, charsetName = "UTF-16LE", hadBom = true)
        }

        if (rawBytes.size >= 2 &&
            rawBytes[0] == 0xFE.toByte() &&
            rawBytes[1] == 0xFF.toByte()
        ) {
            val payloadLen = rawBytes.size - 2
            if (payloadLen % 2 != 0) {
                throw TxtImportException("Malformed UTF-16BE text file (odd byte count).")
            }
            val text = decodeStrict(rawBytes, 2, payloadLen, Charsets.UTF_16BE)
                ?: throw TxtImportException("Malformed UTF-16BE text file.")
            validateDecodedText(text)
            return DecodedTxt(text = text, charsetName = "UTF-16BE", hadBom = true)
        }

        // 2. Reject binary / NUL-laden files before 8-bit decoding
        validateNonUtf16BinaryGuard(rawBytes)

        // 3. Strict UTF-8 (covers pure ASCII and UTF-8 without BOM)
        decodeStrict(rawBytes, 0, rawBytes.size, Charsets.UTF_8)?.let { text ->
            validateDecodedText(text)
            return DecodedTxt(text = text, charsetName = "UTF-8", hadBom = false)
        }

        // 4. Score legacy 8-bit encodings: windows-1251, KOI8-U, windows-1252
        val sampleLen = minOf(rawBytes.size, DETECTION_SAMPLE_BYTES)
        var bestCharset = "windows-1251"
        var bestScore = Long.MIN_VALUE
        for (candidate in LEGACY_CANDIDATES) {
            val cs = runCatching { Charset.forName(candidate) }.getOrNull() ?: continue
            val score = scoreLegacyEncoding(rawBytes, sampleLen, cs, candidate)
            if (score > bestScore) {
                bestScore = score
                bestCharset = candidate
            }
        }

        val winnerCs = Charset.forName(bestCharset)
        val decoded = decodeStrict(rawBytes, 0, rawBytes.size, winnerCs)
            ?: decodeReplacing(rawBytes, 0, rawBytes.size, winnerCs)
        validateDecodedText(decoded)
        return DecodedTxt(text = decoded, charsetName = bestCharset, hadBom = false)
    }

    fun packageToEpub(
        source: ExtractedTxtSource,
        displayName: String?,
        outFile: File,
        charsetOverride: String? = null,
    ): PackagedTxtResult {
        val decoded = decodeBytes(source.rawBytes, charsetOverride)
        val normalized = decoded.text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        if (lines.size > MAX_LINES) {
            throw TxtImportException(
                "Text file exceeds the maximum of $MAX_LINES lines.",
            )
        }

        val blocks = parseBlocks(lines)
        val paragraphCount = blocks.count { it is TextBlock.Paragraph }
        if (blocks.isEmpty() || (paragraphCount == 0 && blocks.none { it is TextBlock.Heading })) {
            throw TxtImportException("Text file contains no readable text.")
        }

        val title = deriveTitle(displayName, blocks)
        val language = detectLanguage(normalized)
        val chapters = buildChapters(blocks, title)

        writeDeterministicEpub(
            outFile = outFile,
            source = source,
            charsetName = decoded.charsetName,
            displayName = displayName,
            title = title,
            language = language,
            chapters = chapters,
            lineCount = lines.size,
        )

        return PackagedTxtResult(
            sourceSha256 = source.sourceSha256,
            charsetName = decoded.charsetName,
            title = title,
            language = language,
            chapterCount = chapters.size,
            lineCount = lines.size,
            paragraphCount = paragraphCount,
        )
    }

    private fun decodeWithExplicitCharset(rawBytes: ByteArray, canonical: String): DecodedTxt {
        val cs = runCatching { Charset.forName(canonical) }.getOrNull()
            ?: throw TxtImportException("Unsupported text encoding: $canonical")
        var offset = 0
        var hadBom = false
        when (canonical) {
            "UTF-8" -> if (rawBytes.size >= 3 && rawBytes[0] == 0xEF.toByte() && rawBytes[1] == 0xBB.toByte() && rawBytes[2] == 0xBF.toByte()) {
                offset = 3
                hadBom = true
            }
            "UTF-16LE" -> if (rawBytes.size >= 2 && rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xFE.toByte()) {
                offset = 2
                hadBom = true
            }
            "UTF-16BE" -> if (rawBytes.size >= 2 && rawBytes[0] == 0xFE.toByte() && rawBytes[1] == 0xFF.toByte()) {
                offset = 2
                hadBom = true
            }
        }
        val text = decodeStrict(rawBytes, offset, rawBytes.size - offset, cs)
            ?: throw TxtImportException("Failed to decode text with encoding $canonical.")
        validateDecodedText(text)
        return DecodedTxt(text = text, charsetName = canonical, hadBom = hadBom)
    }

    private fun resolveCharsetName(raw: String): String? =
        SUPPORTED_ENCODINGS[raw.trim().lowercase(Locale.ROOT)]

    private fun validateNonUtf16BinaryGuard(rawBytes: ByteArray) {
        var controlCount = 0
        val sampleLimit = minOf(rawBytes.size, DETECTION_SAMPLE_BYTES)
        for (i in rawBytes.indices) {
            val b = rawBytes[i].toInt() and 0xFF
            if (b == 0x00) {
                throw TxtImportException("File appears to be binary or corrupted (contains NUL bytes), not plain text.")
            }
            if (i < sampleLimit && b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0C && b != 0x0D) {
                controlCount++
            }
        }
        val maxAllowedControl = maxOf(4, sampleLimit / 50)
        if (controlCount > maxAllowedControl) {
            throw TxtImportException("File appears to be binary or corrupted, not plain text.")
        }
    }

    private fun validateDecodedText(text: String) {
        if (text.isBlank()) {
            throw TxtImportException("Text file contains no readable text.")
        }
        if (text.indexOf('\u0000') >= 0) {
            throw TxtImportException("File appears to be binary or corrupted, not plain text.")
        }
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (_: Exception) {
        null
    }

    private fun decodeReplacing(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    }

    private fun scoreLegacyEncoding(
        rawBytes: ByteArray,
        sampleLen: Int,
        charset: Charset,
        charsetName: String,
    ): Long {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val chars: CharBuffer = decoder.decode(ByteBuffer.wrap(rawBytes, 0, sampleLen))
        val text = chars.toString()

        var score = 0L
        var prev: Char = '\u0000'
        for (i in text.indices) {
            val ch = text[i]
            val code = ch.code
            when {
                ch == '\uFFFD' -> score -= 25
                code in 0x80..0x9F -> score -= 20
                code in 0x2500..0x257F -> score -= 12 // box-drawing chars (common KOI8-U artifact on CP1251)
                isCyrillicLower(ch) -> {
                    score += 3
                    if (ch in COMMON_CYRILLIC_FREQ) score += 2
                    if (ch in UKRAINIAN_SPECIFIC) score += 2
                    if (isCyrillicLower(prev)) score += 4
                    else if (isCyrillicUpper(prev)) score += 3
                    else if (isAsciiLetter(prev)) score -= 6
                }
                isCyrillicUpper(ch) -> {
                    score += 1
                    if (ch in UKRAINIAN_SPECIFIC) score += 2
                    if (isCyrillicLower(prev)) score -= 5
                    else if (isAsciiLetter(prev)) score -= 6
                }
                isLatinAccented(ch) -> {
                    if (ch in UNCOMMON_1252_IN_PROSE) {
                        score -= 4
                    }
                    if (isAsciiLetter(prev)) {
                        score += 5
                    } else if (isLatinAccented(prev)) {
                        score -= 6
                    } else if (i + 1 < text.length && isAsciiLetter(text[i + 1])) {
                        score += 5
                    }
                }
                ch in SMART_PUNCT_1252 -> {
                    score += 4
                }
                isAsciiLetter(ch) -> {
                    if (isCyrillic(prev)) score -= 6
                }
            }
            prev = ch
        }

        // Slight tie-breaker preference for windows-1251 over KOI8-U only when scores tie exactly
        if (charsetName == "windows-1251") score += 1
        return score
    }

    private fun isCyrillicLower(ch: Char): Boolean =
        ch in '\u0430'..'\u044F' || ch == 'є' || ch == 'і' || ch == 'ї' || ch == 'ґ' || ch == 'ё'

    private fun isCyrillicUpper(ch: Char): Boolean =
        ch in '\u0410'..'\u042F' || ch == 'Є' || ch == 'І' || ch == 'Ї' || ch == 'Ґ' || ch == 'Ё'

    private fun isCyrillic(ch: Char): Boolean = isCyrillicLower(ch) || isCyrillicUpper(ch)

    private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

    private fun isLatinAccented(ch: Char): Boolean =
        ch in '\u00C0'..'\u00D6' || ch in '\u00D8'..'\u00F6' || ch in '\u00F8'..'\u00FF'

    /**
     * Converts normalized lines into structured blocks (headings, paragraphs, scene breaks).
     *
     * Uses blank-line paragraphing when blank lines are present; falls back to per-line
     * paragraphs when the entire document contains no blank lines at all.
     */
    private fun parseBlocks(lines: List<String>): List<TextBlock> {
        val hasBlankLines = lines.any { it.isBlank() }

        // First collect raw groups of non-blank lines with their 1-based start line.
        data class RawGroup(val lines: List<String>, val startLine: Int, val isolatedByBlanks: Boolean)

        val groups = mutableListOf<RawGroup>()
        if (hasBlankLines) {
            var current = mutableListOf<String>()
            var groupStart = 1
            for (idx in lines.indices) {
                val line = lines[idx]
                if (line.isBlank()) {
                    if (current.isNotEmpty()) {
                        groups.add(RawGroup(current, groupStart, isolatedByBlanks = true))
                        current = mutableListOf()
                    }
                } else {
                    if (current.isEmpty()) groupStart = idx + 1
                    current.add(line)
                }
            }
            if (current.isNotEmpty()) {
                groups.add(RawGroup(current, groupStart, isolatedByBlanks = true))
            }
        } else {
            for (idx in lines.indices) {
                val line = lines[idx]
                if (line.isNotBlank()) {
                    groups.add(RawGroup(listOf(line), idx + 1, isolatedByBlanks = false))
                }
            }
        }

        // Pre-scan for Roman numeral headings so standalone "I" only activates if another Roman
        // numeral heading (e.g. "II", "III") also appears in the document.
        val multiRomanNumerals = groups.count { g ->
            g.lines.size == 1 && g.isolatedByBlanks && isMultiCharRomanHeading(g.lines[0].trim())
        }
        val allowSingleIRoman = multiRomanNumerals > 0

        val out = mutableListOf<TextBlock>()
        for (group in groups) {
            val trimmedLines = group.lines.map { collapseInlineSpaces(it) }.filter { it.isNotEmpty() }
            if (trimmedLines.isEmpty()) continue

            if (trimmedLines.size == 1) {
                val single = trimmedLines[0]
                when {
                    RE_SCENE_BREAK.matches(single) -> out.add(TextBlock.SceneBreak(group.startLine))
                    isConservativeHeading(single, group.isolatedByBlanks, allowSingleIRoman) ->
                        out.add(TextBlock.Heading(single, group.startLine))
                    else -> addSplitParagraphs(out, single, group.startLine)
                }
                continue
            }

            // Multi-line group: check if line 1 is an explicit chapter heading followed by either
            // a short subtitle (2-line block) or body text.
            val first = trimmedLines[0]
            if (isExplicitHeading(first)) {
                if (trimmedLines.size == 2 && isShortSubtitle(trimmedLines[1])) {
                    out.add(TextBlock.Heading("$first — ${trimmedLines[1]}", group.startLine))
                    continue
                }
                out.add(TextBlock.Heading(first, group.startLine))
                val bodyJoined = trimmedLines.drop(1).joinToString(" ")
                addSplitParagraphs(out, bodyJoined, group.startLine + 1)
                continue
            }

            val joined = trimmedLines.joinToString(" ")
            addSplitParagraphs(out, joined, group.startLine)
        }

        return out
    }

    private fun isExplicitHeading(line: String): Boolean {
        if (line.length !in 1..100) return false
        if (line.endsWith(',') || line.endsWith(';')) return false
        return RE_NUMBERED_HEADING.matches(line) || RE_STRUCTURAL_HEADING.matches(line)
    }

    private fun isMultiCharRomanHeading(line: String): Boolean {
        val m = RE_ROMAN_HEADING.matchEntire(line) ?: return false
        val numeral = m.groupValues[1]
        return numeral.length >= 2 && isValidRomanNumeral(numeral)
    }

    private fun isConservativeHeading(
        line: String,
        isolatedByBlanks: Boolean,
        allowSingleIRoman: Boolean,
    ): Boolean {
        if (isExplicitHeading(line)) return true
        if (isolatedByBlanks) {
            val m = RE_ROMAN_HEADING.matchEntire(line)
            if (m != null) {
                val numeral = m.groupValues[1]
                if (numeral == "I") return allowSingleIRoman
                return isValidRomanNumeral(numeral)
            }
        }
        return false
    }

    private fun isValidRomanNumeral(s: String): Boolean {
        if (s.isEmpty() || s.length > 7) return false
        return Regex("""^M{0,3}(CM|CD|D?C{0,3})(XC|XL|L?X{0,3})(IX|IV|V?I{0,3})$""").matches(s)
    }

    private fun isShortSubtitle(line: String): Boolean {
        if (line.length !in 2..80) return false
        if (line.endsWith('.') || line.endsWith('!') || line.endsWith('?') || line.endsWith(',')) return false
        return true
    }

    private fun addSplitParagraphs(out: MutableList<TextBlock>, text: String, startLine: Int) {
        if (text.length <= MAX_PARAGRAPH_CHARS) {
            out.add(TextBlock.Paragraph(text, startLine))
            return
        }
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + MAX_PARAGRAPH_CHARS, text.length)
            val splitAt = if (end < text.length) {
                val lastSpace = text.lastIndexOf(' ', end)
                if (lastSpace > offset + MAX_PARAGRAPH_CHARS / 2) lastSpace else end
            } else {
                end
            }
            val chunk = text.substring(offset, splitAt).trim()
            if (chunk.isNotEmpty()) {
                out.add(TextBlock.Paragraph(chunk, startLine))
            }
            offset = if (splitAt == end) end else splitAt + 1
        }
    }

    private fun deriveTitle(displayName: String?, blocks: List<TextBlock>): String {
        val fromFile = stripTxtExtension(displayName)?.trim()?.takeIf { it.isNotBlank() }
        if (fromFile != null) return fromFile
        val firstHeading = blocks.firstOrNull { it is TextBlock.Heading } as? TextBlock.Heading
        if (firstHeading != null) return firstHeading.title.take(120)
        val firstPara = blocks.firstOrNull { it is TextBlock.Paragraph } as? TextBlock.Paragraph
        if (firstPara != null && firstPara.text.length <= 100) return firstPara.text
        return "Без назви"
    }

    private fun buildChapters(blocks: List<TextBlock>, bookTitle: String): List<ChapterSpec> {
        val headingIndices = blocks.indices.filter { blocks[it] is TextBlock.Heading }
        var paragraphCounter = 0

        fun renderBlocksHtml(slice: List<TextBlock>, headingTitle: String?, headingAnchor: String): String =
            buildString {
                if (headingTitle != null) {
                    append("""  <h1 id="$headingAnchor">${xmlEscape(headingTitle)}</h1>""").append('\n')
                }
                for (block in slice) {
                    when (block) {
                        is TextBlock.Heading -> {
                            append("""  <h2>${xmlEscape(block.title)}</h2>""").append('\n')
                        }
                        is TextBlock.Paragraph -> {
                            paragraphCounter++
                            append("""  <p id="p-$paragraphCounter" data-line="${block.startLine}">${xmlEscape(block.text)}</p>""")
                                .append('\n')
                        }
                        is TextBlock.SceneBreak -> {
                            append("""  <hr class="scene-break"/>""").append('\n')
                        }
                    }
                }
            }

        // Single-chapter fallback when no chapter headings are detected
        if (headingIndices.isEmpty()) {
            val body = renderBlocksHtml(blocks, headingTitle = bookTitle, headingAnchor = "ch-1")
            return listOf(
                ChapterSpec(
                    id = "ch0001",
                    href = "ch0001.xhtml",
                    title = bookTitle,
                    anchorId = "ch-1",
                    bodyHtml = body,
                ),
            )
        }

        val chapters = mutableListOf<ChapterSpec>()

        fun addChapter(title: String, slice: List<TextBlock>) {
            val idx = chapters.size + 1
            val id = "ch%04d".format(Locale.ROOT, idx)
            val anchorId = "ch-$idx"
            chapters.add(
                ChapterSpec(
                    id = id,
                    href = "$id.xhtml",
                    title = title,
                    anchorId = anchorId,
                    bodyHtml = renderBlocksHtml(slice, headingTitle = title, headingAnchor = anchorId),
                ),
            )
        }

        // Preserve any front-matter paragraphs before the first detected chapter heading
        val firstHeadingIdx = headingIndices.first()
        if (firstHeadingIdx > 0) {
            val preBlocks = blocks.subList(0, firstHeadingIdx)
            if (preBlocks.any { it is TextBlock.Paragraph }) {
                addChapter(bookTitle, preBlocks)
            }
        }

        // Build one chapter per detected heading (bounded by MAX_CHAPTERS)
        val effectiveHeadings = if (headingIndices.size > MAX_CHAPTERS) {
            headingIndices.take(MAX_CHAPTERS)
        } else {
            headingIndices
        }

        for (hPos in effectiveHeadings.indices) {
            val startIdx = effectiveHeadings[hPos]
            val endIdx = if (hPos + 1 < effectiveHeadings.size) effectiveHeadings[hPos + 1] else blocks.size
            val heading = blocks[startIdx] as TextBlock.Heading
            val bodySlice = if (startIdx + 1 < endIdx) blocks.subList(startIdx + 1, endIdx) else emptyList()
            addChapter(heading.title, bodySlice)
        }

        return chapters
    }

    private fun writeDeterministicEpub(
        outFile: File,
        source: ExtractedTxtSource,
        charsetName: String,
        displayName: String?,
        title: String,
        language: String,
        chapters: List<ChapterSpec>,
        lineCount: Int,
    ) {
        val escapedTitle = xmlEscape(title)
        val escapedLang = xmlEscape(language)

        val manifestXml = buildString {
            append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            for (ch in chapters) {
                append("""    <item id="${xmlEscape(ch.id)}" href="${xmlEscape(ch.href)}" media-type="application/xhtml+xml"/>""").append('\n')
            }
        }

        val spineXml = buildString {
            for (ch in chapters) {
                append("""    <itemref idref="${xmlEscape(ch.id)}"/>""").append('\n')
            }
        }

        val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:txt:${source.sourceSha256}</dc:identifier>
    <dc:title>$escapedTitle</dc:title>
    <dc:language>$escapedLang</dc:language>
  </metadata>
  <manifest>
$manifestXml  </manifest>
  <spine>
$spineXml  </spine>
</package>"""

        val navXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">""").append('\n')
            append("""<head><title>$escapedTitle</title></head>""").append('\n')
            append("""<body><nav epub:type="toc"><ol>""").append('\n')
            for (ch in chapters) {
                append("""<li><a href="${xmlEscape(ch.href)}">${xmlEscape(ch.title)}</a></li>""").append('\n')
            }
            append("""</ol></nav></body></html>""")
        }

        val sourceMetaJson = buildString {
            append('{')
            append(""""sourceFormat":"txt",""")
            append(""""sourceSha256":${jsonString(source.sourceSha256)},""")
            append(""""charset":${jsonString(charsetName)},""")
            append(""""originalFileName":${jsonString(displayName ?: "")},""")
            append(""""chapterCount":${chapters.size},""")
            append(""""lineCount":$lineCount""")
            append('}')
        }

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            fun putBytes(name: String, bytes: ByteArray) {
                val entry = ZipEntry(name).apply { time = 0L }
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
            fun putText(name: String, text: String) = putBytes(name, text.toByteArray(Charsets.UTF_8))

            // 1. Uncompressed STORED mimetype first (valid EPUB 3)
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                time = 0L
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            // 2. Container + preserved original TXT source bytes
            putText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            putBytes(SOURCE_ENTRY_PATH, source.rawBytes)
            putText(SOURCE_META_ENTRY_PATH, sourceMetaJson)

            // 3. OPF + Nav TOC
            putText("OEBPS/package.opf", opfXml)
            putText("OEBPS/nav.xhtml", navXml)

            // 4. Deterministic XHTML chapters
            for (ch in chapters) {
                val xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>${xmlEscape(ch.title)}</title></head>
<body>
${ch.bodyHtml}</body>
</html>"""
                putText("OEBPS/${ch.href}", xhtml)
            }
        }
    }

    private fun detectLanguage(text: String): String {
        var cyrillicCount = 0
        var ukSpecificCount = 0
        val limit = minOf(text.length, 32_768)
        for (i in 0 until limit) {
            val ch = text[i]
            if (ch in UKRAINIAN_SPECIFIC) {
                ukSpecificCount++
                cyrillicCount++
            } else if (isCyrillic(ch)) {
                cyrillicCount++
            }
        }
        return when {
            ukSpecificCount > 0 -> "uk"
            cyrillicCount > 10 -> "ru"
            else -> "en"
        }
    }

    private fun collapseInlineSpaces(s: String): String = RE_WS.replace(s, " ").trim()

    private fun stripTxtExtension(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return when {
            base.endsWith(".txt", ignoreCase = true) -> base.dropLast(4)
            base.endsWith(".text", ignoreCase = true) -> base.dropLast(5)
            else -> base
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun xmlEscape(value: String): String = buildString(value.length) {
        value.codePoints().forEachOrdered { code ->
            when (code) {
                '&'.code -> append("&amp;")
                '<'.code -> append("&lt;")
                '>'.code -> append("&gt;")
                '"'.code -> append("&quot;")
                9, 10, 13, in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> appendCodePoint(code)
            }
        }
    }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
