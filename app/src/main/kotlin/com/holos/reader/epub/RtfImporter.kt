package com.holos.reader.epub

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RtfImportException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Bounded Rich Text Format (`.rtf`) parser, preview builder, & deterministic EPUB 3 packager (#202).
 */
object RtfImporter {

    const val MAX_RTF_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_GROUP_DEPTH: Int = 128
    const val MAX_PARAGRAPHS: Int = 200_000
    const val MAX_PARAGRAPH_CHARS: Int = 16_384
    const val MAX_CHAPTERS: Int = 2_000

    const val SOURCE_ENTRY_PATH = "META-INF/holos-source.rtf"
    const val SOURCE_META_ENTRY_PATH = "META-INF/holos-source-meta.json"

    private val SUPPORTED_CODE_PAGES: Map<Int, String> = mapOf(
        437 to "IBM437",
        850 to "IBM850",
        866 to "IBM866",
        1250 to "windows-1250",
        1251 to "windows-1251",
        1252 to "windows-1252",
        1253 to "windows-1253",
        1254 to "windows-1254",
        1255 to "windows-1255",
        1256 to "windows-1256",
        1257 to "windows-1257",
        1258 to "windows-1258",
        20866 to "KOI8-R",
        21866 to "KOI8-U",
        28591 to "ISO-8859-1",
        28595 to "ISO-8859-5",
        65001 to "UTF-8",
    )

    private val FCHARSET_TO_CHARSET: Map<Int, String> = mapOf(
        0 to "windows-1252",
        161 to "windows-1253",
        162 to "windows-1254",
        163 to "windows-1258",
        177 to "windows-1255",
        178 to "windows-1256",
        186 to "windows-1257",
        204 to "windows-1251",
        238 to "windows-1250",
    )

    private val SKIP_DESTINATIONS: Set<String> = setOf(
        "fonttbl", "colortbl", "stylesheet", "pict", "shppict", "nonshppict",
        "object", "objdata", "objclass",
        "header", "headerl", "headerr", "headerf",
        "footer", "footerl", "footerr", "footerf",
        "listtable", "listoverridetable", "revtbl", "rsidtbl",
        "mmathPr", "themedata", "colorschememapping", "datastore",
        "latentstyles", "pgdsctbl", "generator", "xmlnstbl",
        "bkmkstart", "bkmkend", "xe", "tc", "rxe", "fldinst", "datafield",
        "pntext", "pnseclvl", "ftnsep", "ftnsepc", "aftnsep", "aftnsepc", "ftncn", "aftncn",
    )

    private val RE_SCENE_BREAK = Regex("""^(?:\*\s*){3,}$|^(?:-\s*){3,}$|^(?:=\s*){3,}$|^(?:~\s*){3,}$""")

    private val WORD_NUMBERS = listOf(
        "перший", "другий", "третій", "четвертий", "п'ятий", "п’ятий",
        "шостий", "сьомий", "восьмий", "дев'ятий", "дев’ятий", "десятий",
        "перша", "друга", "третя", "четверта", "п'ята", "п’ята",
        "первый", "второй", "третий", "четвёртый", "четвертый", "пятый",
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "first", "second", "third", "fourth", "fifth",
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

    private val UKRAINIAN_SPECIFIC = setOf('і', 'ї', 'є', 'ґ', 'І', 'Ї', 'Є', 'Ґ')

    data class ExtractedRtfSource(
        val rawBytes: ByteArray,
        val sourceSha256: String,
    )

    data class StyleFlags(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val superScript: Boolean = false,
        val subScript: Boolean = false,
    )

    data class StyledRun(
        val text: String,
        val style: StyleFlags = StyleFlags(),
    )

    data class ParsedParagraph(
        val runs: List<StyledRun>,
        val outlineLevel: Int? = null,
    ) {
        val plainText: String
            get() = runs.joinToString("") { it.text }
    }

    data class ParsedRtfDocument(
        val title: String?,
        val author: String?,
        val charsetName: String,
        val codePage: Int?,
        val paragraphs: List<ParsedParagraph>,
        val skippedDestinations: List<String>,
    )

    data class RtfPreview(
        val title: String,
        val author: String?,
        val charsetName: String,
        val language: String,
        val paragraphCount: Int,
        val chapterCount: Int,
        val skippedDestinations: List<String>,
        val sampleParagraphs: List<String>,
        val sourceSha256: String,
    )

    data class PackagedRtfResult(
        val sourceSha256: String,
        val charsetName: String,
        val title: String,
        val author: String?,
        val language: String,
        val chapterCount: Int,
        val paragraphCount: Int,
        val skippedDestinations: List<String>,
    )

    private data class GroupState(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var strike: Boolean = false,
        var superScript: Boolean = false,
        var subScript: Boolean = false,
        var uc: Int = 1,
        var fontId: Int? = null,
        var outlineLevel: Int? = null,
        var skip: Boolean = false,
        var inFontTbl: Boolean = false,
        var inInfo: Boolean = false,
        var infoField: String? = null,
        var ignorableNext: Boolean = false,
        var isGroupStart: Boolean = true,
    ) {
        fun styleFlags(): StyleFlags = StyleFlags(bold, italic, underline, strike, superScript, subScript)
        fun resetCharFormatting() {
            bold = false; italic = false; underline = false; strike = false; superScript = false; subScript = false
        }
        fun copyForChild(): GroupState = copy(ignorableNext = false, isGroupStart = true)
    }

    private sealed class DocBlock {
        class Heading(val title: String) : DocBlock()
        class Paragraph(val runs: List<StyledRun>) : DocBlock()
        object SceneBreak : DocBlock()
    }

    private data class ChapterSpec(
        val id: String,
        val href: String,
        val title: String,
        val anchorId: String,
        val bodyHtml: String,
    )

    fun readRawRtfFile(file: File, maxBytes: Long = MAX_RTF_BYTES): ExtractedRtfSource {
        if (!file.exists() || !file.isFile) throw RtfImportException("RTF file does not exist.")
        val len = file.length()
        if (len > maxBytes) throw RtfImportException("RTF file exceeds the ${maxBytes / (1024 * 1024)} MB limit.")
        if (len <= 0L) throw RtfImportException("RTF file is empty.")
        val raw = file.readBytes()
        if (raw.isEmpty()) throw RtfImportException("RTF file is empty.")
        return ExtractedRtfSource(rawBytes = raw, sourceSha256 = sha256Hex(raw))
    }

    fun looksLikeRtfHeader(header: ByteArray): Boolean {
        if (header.isEmpty()) return false
        var i = 0
        if (header.size >= 3 && header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte()) {
            i = 3
        }
        while (i < header.size && isAsciiWhitespace(header[i].toInt() and 0xFF)) i++
        if (i + 5 > header.size) return false
        return header[i] == '{'.code.toByte() &&
            header[i + 1] == '\\'.code.toByte() &&
            header[i + 2] == 'r'.code.toByte() &&
            header[i + 3] == 't'.code.toByte() &&
            header[i + 4] == 'f'.code.toByte()
    }

    fun parseRtf(
        rawBytes: ByteArray,
        maxBytes: Long = MAX_RTF_BYTES,
        isCancelled: () -> Boolean = { false },
    ): ParsedRtfDocument {
        if (rawBytes.isEmpty()) throw RtfImportException("RTF file is empty.")
        if (rawBytes.size.toLong() > maxBytes) {
            throw RtfImportException("RTF file exceeds the ${maxBytes / (1024 * 1024)} MB limit.")
        }

        var pos = 0
        if (rawBytes.size >= 3 && rawBytes[0] == 0xEF.toByte() && rawBytes[1] == 0xBB.toByte() && rawBytes[2] == 0xBF.toByte()) {
            pos = 3
        }
        while (pos < rawBytes.size && isAsciiWhitespace(rawBytes[pos].toInt() and 0xFF)) pos++
        if (pos + 5 > rawBytes.size ||
            rawBytes[pos] != '{'.code.toByte() ||
            rawBytes[pos + 1] != '\\'.code.toByte() ||
            rawBytes[pos + 2] != 'r'.code.toByte() ||
            rawBytes[pos + 3] != 't'.code.toByte() ||
            rawBytes[pos + 4] != 'f'.code.toByte()
        ) {
            throw RtfImportException("File is not a valid RTF document (missing {\\rtf header).")
        }

        var docCharsetName = "windows-1252"
        var docCharset: Charset = Charset.forName(docCharsetName)
        var docCodePage: Int? = null
        var hasExplicitAnsicpg = false
        var sawUnsupportedMacEncoding = false

        val fontCharsets = HashMap<Int, String>()
        var currentFontTableEntryId: Int? = null
        val skippedDestinations = LinkedHashSet<String>()

        var infoTitle: String? = null
        var infoAuthor: String? = null
        val infoBuf = StringBuilder()

        val paragraphs = ArrayList<ParsedParagraph>()
        val currentRuns = ArrayList<StyledRun>()
        var currentParagraphOutline: Int? = null
        val pendingHexBytes = ByteArrayOutputStream()

        val stack = ArrayDeque<GroupState>()
        var state = GroupState()
        var depth = 0
        var sawRootGroup = false
        var skipFallbackRemaining = 0

        fun activeCharset(): Charset {
            if (!hasExplicitAnsicpg) {
                val fid = state.fontId
                if (fid != null) {
                    val fcs = fontCharsets[fid]
                    if (fcs != null) {
                        return runCatching { Charset.forName(fcs) }.getOrDefault(docCharset)
                    }
                }
            }
            return docCharset
        }

        fun appendStyledText(text: String) {
            if (text.isEmpty()) return
            if (state.infoField != null) {
                if (infoBuf.length < 512) infoBuf.append(text)
                return
            }
            if (state.skip) return
            val style = state.styleFlags()
            val lastIdx = currentRuns.lastIndex
            if (lastIdx >= 0 && currentRuns[lastIdx].style == style) {
                currentRuns[lastIdx] = StyledRun(currentRuns[lastIdx].text + text, style)
            } else {
                currentRuns.add(StyledRun(text, style))
            }
        }

        fun flushPendingBytes() {
            if (pendingHexBytes.size() == 0) return
            val bytes = pendingHexBytes.toByteArray()
            pendingHexBytes.reset()
            if (state.skip && state.infoField == null) return
            appendStyledText(decodeBytesReplacing(bytes, activeCharset()))
        }

        fun flushParagraph() {
            flushPendingBytes()
            if (currentRuns.isEmpty()) {
                currentParagraphOutline = null
                return
            }
            val trimmedRuns = trimStyledRuns(currentRuns)
            currentRuns.clear()
            val outline = currentParagraphOutline
            currentParagraphOutline = null
            if (trimmedRuns.isEmpty()) return
            if (paragraphs.size >= MAX_PARAGRAPHS) {
                throw RtfImportException("RTF file exceeds the maximum of $MAX_PARAGRAPHS paragraphs.")
            }
            paragraphs.add(ParsedParagraph(runs = trimmedRuns, outlineLevel = outline))
        }

        fun checkCancelled() {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("RTF import cancelled")
            }
        }

        val len = rawBytes.size
        var nextCancelCheck = 1024

        while (pos < len) {
            if (pos >= nextCancelCheck) {
                checkCancelled()
                nextCancelCheck = pos + 1024
            }

            val b = rawBytes[pos].toInt() and 0xFF
            when (b) {
                '{'.code -> {
                    flushPendingBytes()
                    skipFallbackRemaining = 0
                    if (sawRootGroup && depth == 0) break
                    if (depth >= MAX_GROUP_DEPTH) {
                        throw RtfImportException("RTF file exceeds maximum group nesting depth ($MAX_GROUP_DEPTH).")
                    }
                    if (depth > 0) {
                        stack.addLast(state)
                        state = state.copyForChild()
                    } else {
                        sawRootGroup = true
                        state = GroupState(isGroupStart = true)
                    }
                    depth++
                    pos++
                }

                '}'.code -> {
                    flushPendingBytes()
                    skipFallbackRemaining = 0
                    if (depth <= 0) {
                        throw RtfImportException("RTF file is malformed: unexpected closing brace '}'.")
                    }
                    if (state.infoField != null) {
                        val value = collapseInlineSpaces(infoBuf.toString())
                        infoBuf.setLength(0)
                        if (value.isNotEmpty()) {
                            when (state.infoField) {
                                "title" -> if (infoTitle == null) infoTitle = value
                                "author" -> if (infoAuthor == null) infoAuthor = value
                            }
                        }
                    }
                    depth--
                    pos++
                    if (depth == 0) {
                        flushParagraph()
                        break
                    }
                    state = stack.removeLast()
                    if (!state.inFontTbl) currentFontTableEntryId = null
                }

                '\r'.code, '\n'.code -> pos++

                '\\'.code -> {
                    pos++
                    if (pos >= len) {
                        throw RtfImportException("RTF file is truncated: trailing backslash at end of file.")
                    }
                    val next = rawBytes[pos].toInt() and 0xFF
                    when {
                        next == '\\'.code || next == '{'.code || next == '}'.code -> {
                            pos++
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                            else { flushPendingBytes(); appendStyledText(next.toChar().toString()) }
                        }

                        next == '\''.code -> {
                            pos++
                            if (pos + 2 > len) {
                                throw RtfImportException("RTF file is truncated: incomplete hex escape at byte offset $pos.")
                            }
                            val hi = hexDigit(rawBytes[pos].toInt() and 0xFF)
                            val lo = hexDigit(rawBytes[pos + 1].toInt() and 0xFF)
                            if (hi < 0 || lo < 0) {
                                throw RtfImportException("RTF file is malformed: invalid hex escape at byte offset $pos.")
                            }
                            pos += 2
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                            else if (!state.skip || state.infoField != null) pendingHexBytes.write((hi shl 4) or lo)
                        }

                        next == '*'.code -> {
                            pos++
                            state.ignorableNext = true
                        }

                        next == '~'.code -> {
                            pos++
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                            else { flushPendingBytes(); appendStyledText("\u00A0") }
                        }

                        next == '_'.code -> {
                            pos++
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                            else { flushPendingBytes(); appendStyledText("\u2011") }
                        }

                        next == '-'.code -> {
                            pos++
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                        }

                        next == '\r'.code || next == '\n'.code -> {
                            pos++
                            if (next == '\r'.code && pos < len && rawBytes[pos] == '\n'.code.toByte()) pos++
                            skipFallbackRemaining = 0
                            state.isGroupStart = false
                            if (!state.skip) flushParagraph()
                        }

                        isAsciiLetter(next) -> {
                            val wordStart = pos
                            while (pos < len && isAsciiLetter(rawBytes[pos].toInt() and 0xFF)) pos++
                            val word = String(rawBytes, wordStart, pos - wordStart, Charsets.US_ASCII)

                            var hasParam = false
                            var param = 0
                            var negative = false
                            if (pos < len && rawBytes[pos] == '-'.code.toByte()) { negative = true; pos++ }
                            val digitStart = pos
                            var paramOverflow = false
                            while (pos < len && isAsciiDigit(rawBytes[pos].toInt() and 0xFF)) {
                                val d = (rawBytes[pos].toInt() and 0xFF) - '0'.code
                                if (param > 100_000_000) paramOverflow = true else param = param * 10 + d
                                pos++
                            }
                            if (pos > digitStart) { hasParam = true; if (negative) param = -param } else if (negative) pos--
                            if (pos < len && rawBytes[pos] == ' '.code.toByte()) pos++

                            val wasGroupStart = state.isGroupStart
                            val wasIgnorable = state.ignorableNext
                            state.isGroupStart = false
                            state.ignorableNext = false

                            if (wasIgnorable) {
                                if (!state.skip) skippedDestinations.add(word)
                                state.skip = true
                                continue
                            }

                            if (word == "bin") {
                                val binLen = if (hasParam) param else 0
                                if (paramOverflow || binLen < 0 || binLen.toLong() > maxBytes || pos + binLen > len) {
                                    throw RtfImportException("RTF file is truncated or malformed: invalid \\bin$binLen length.")
                                }
                                pos += binLen
                                continue
                            }

                            if (state.inFontTbl) {
                                when (word) {
                                    "f" -> if (hasParam) currentFontTableEntryId = param
                                    "fcharset" -> if (hasParam) {
                                        val fid = currentFontTableEntryId
                                        if (fid != null) {
                                            FCHARSET_TO_CHARSET[param]?.let { fontCharsets[fid] = it }
                                        }
                                    }
                                }
                                continue
                            }

                            if (state.inInfo && wasGroupStart) {
                                when (word) {
                                    "title" -> { state.infoField = "title"; infoBuf.setLength(0); continue }
                                    "author" -> { state.infoField = "author"; infoBuf.setLength(0); continue }
                                }
                            }

                            if (word == "fonttbl" && wasGroupStart) {
                                if (!state.skip) skippedDestinations.add(word)
                                state.skip = true; state.inFontTbl = true; continue
                            }
                            if (word == "info" && wasGroupStart) {
                                if (!state.skip) skippedDestinations.add(word)
                                state.skip = true; state.inInfo = true; continue
                            }
                            if (word in SKIP_DESTINATIONS && (wasGroupStart || word == "pict")) {
                                if (!state.skip) skippedDestinations.add(word)
                                state.skip = true; continue
                            }

                            when (word) {
                                "ansi" -> sawUnsupportedMacEncoding = false
                                "mac" -> sawUnsupportedMacEncoding = true
                                "pc" -> if (!hasExplicitAnsicpg) {
                                    docCharsetName = "IBM437"; docCharset = Charset.forName(docCharsetName); docCodePage = 437
                                }
                                "pca" -> if (!hasExplicitAnsicpg) {
                                    docCharsetName = "IBM850"; docCharset = Charset.forName(docCharsetName); docCodePage = 850
                                }
                                "ansicpg" -> {
                                    if (!hasParam || paramOverflow) {
                                        throw RtfImportException("Unsupported RTF encoding: malformed \\ansicpg parameter.")
                                    }
                                    val mapped = SUPPORTED_CODE_PAGES[param]
                                        ?: throw RtfImportException("Unsupported RTF encoding: \\ansicpg$param.")
                                    val cs = runCatching { Charset.forName(mapped) }.getOrNull()
                                        ?: throw RtfImportException("Unsupported RTF encoding: \\ansicpg$param ($mapped).")
                                    docCharsetName = mapped; docCharset = cs; docCodePage = param
                                    hasExplicitAnsicpg = true; sawUnsupportedMacEncoding = false
                                }
                                "uc" -> if (hasParam && param in 0..16) state.uc = param
                                "u" -> if (hasParam && !paramOverflow) {
                                    flushPendingBytes()
                                    val codeUnit = if (param < 0) param + 65536 else param
                                    if (codeUnit in 0..0xFFFF) appendStyledText(codeUnit.toChar().toString())
                                    skipFallbackRemaining = state.uc
                                }
                                else -> {
                                    if (state.skip && state.infoField == null) continue
                                    skipFallbackRemaining = 0
                                    handleBodyControlWord(
                                        word, hasParam, param, state,
                                        ::flushPendingBytes, ::appendStyledText, ::flushParagraph,
                                    ) { level -> currentParagraphOutline = level }
                                }
                            }
                        }

                        else -> {
                            pos++
                            state.isGroupStart = false
                            if (skipFallbackRemaining > 0) skipFallbackRemaining--
                        }
                    }
                }

                else -> {
                    pos++
                    state.isGroupStart = false
                    if (skipFallbackRemaining > 0) {
                        skipFallbackRemaining--
                    } else if (!state.skip || state.infoField != null) {
                        if (b >= 0x80) pendingHexBytes.write(b)
                        else if (b >= 0x20 || b == 0x09) { flushPendingBytes(); appendStyledText(b.toChar().toString()) }
                    }
                }
            }
        }

        if (!sawRootGroup) throw RtfImportException("File is not a valid RTF document (missing {\\rtf header).")
        if (depth != 0) throw RtfImportException("RTF file is truncated: $depth unclosed group brace(s) at end of file.")
        if (sawUnsupportedMacEncoding && !hasExplicitAnsicpg) {
            throw RtfImportException("Unsupported RTF encoding: \\mac without a supported \\ansicpg code page.")
        }

        flushParagraph()
        if (paragraphs.isEmpty()) throw RtfImportException("RTF file contains no readable text.")

        return ParsedRtfDocument(
            title = infoTitle,
            author = infoAuthor,
            charsetName = docCharsetName,
            codePage = docCodePage,
            paragraphs = paragraphs,
            skippedDestinations = skippedDestinations.toList(),
        )
    }

    fun preview(
        source: ExtractedRtfSource,
        displayName: String?,
        maxSampleParagraphs: Int = 5,
        isCancelled: () -> Boolean = { false },
    ): RtfPreview {
        val parsed = parseRtf(source.rawBytes, isCancelled = isCancelled)
        val blocks = buildDocBlocks(parsed.paragraphs)
        val title = deriveTitle(displayName, parsed.title, blocks)
        val plainSample = parsed.paragraphs.take(20).joinToString("\n") { it.plainText }
        val language = detectLanguage(plainSample)
        val chapters = buildChapters(blocks, title)
        val samples = parsed.paragraphs
            .asSequence()
            .map { it.plainText.trim() }
            .filter { it.isNotEmpty() }
            .take(maxSampleParagraphs.coerceAtLeast(1))
            .map { if (it.length > 220) it.take(220) + "…" else it }
            .toList()

        return RtfPreview(
            title = title,
            author = parsed.author,
            charsetName = parsed.charsetName,
            language = language,
            paragraphCount = parsed.paragraphs.size,
            chapterCount = chapters.size,
            skippedDestinations = parsed.skippedDestinations,
            sampleParagraphs = samples,
            sourceSha256 = source.sourceSha256,
        )
    }

    fun packageToEpub(
        source: ExtractedRtfSource,
        displayName: String?,
        outFile: File,
        isCancelled: () -> Boolean = { false },
    ): PackagedRtfResult {
        val parsed = parseRtf(source.rawBytes, isCancelled = isCancelled)
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("RTF import cancelled")
        }
        val blocks = buildDocBlocks(parsed.paragraphs)
        if (blocks.isEmpty()) throw RtfImportException("RTF file contains no readable text.")

        val title = deriveTitle(displayName, parsed.title, blocks)
        val fullSample = parsed.paragraphs.take(80).joinToString("\n") { it.plainText }
        val language = detectLanguage(fullSample)
        val chapters = buildChapters(blocks, title)

        writeDeterministicEpub(outFile, source, parsed, displayName, title, language, chapters)

        return PackagedRtfResult(
            sourceSha256 = source.sourceSha256,
            charsetName = parsed.charsetName,
            title = title,
            author = parsed.author,
            language = language,
            chapterCount = chapters.size,
            paragraphCount = parsed.paragraphs.size,
            skippedDestinations = parsed.skippedDestinations,
        )
    }

    private fun handleBodyControlWord(
        word: String,
        hasParam: Boolean,
        param: Int,
        state: GroupState,
        flushPendingBytes: () -> Unit,
        appendStyledText: (String) -> Unit,
        flushParagraph: () -> Unit,
        setOutlineLevel: (Int?) -> Unit,
    ) {
        when (word) {
            "par", "sect", "page" -> flushParagraph()
            "pard" -> setOutlineLevel(null)
            "plain" -> { flushPendingBytes(); state.resetCharFormatting() }
            "b" -> { flushPendingBytes(); state.bold = !(hasParam && param == 0) }
            "i" -> { flushPendingBytes(); state.italic = !(hasParam && param == 0) }
            "ul", "uld", "uldb", "ulw", "ulth", "ulwave" -> {
                flushPendingBytes(); state.underline = !(hasParam && param == 0)
            }
            "ulnone" -> { flushPendingBytes(); state.underline = false }
            "strike", "striked" -> { flushPendingBytes(); state.strike = !(hasParam && param == 0) }
            "super" -> {
                flushPendingBytes()
                state.superScript = !(hasParam && param == 0)
                if (state.superScript) state.subScript = false
            }
            "sub" -> {
                flushPendingBytes()
                state.subScript = !(hasParam && param == 0)
                if (state.subScript) state.superScript = false
            }
            "nosupersub" -> { flushPendingBytes(); state.superScript = false; state.subScript = false }
            "f" -> if (hasParam) { flushPendingBytes(); state.fontId = param }
            "outlinelevel" -> if (hasParam && param in 0..2) setOutlineLevel(param)
            "line", "tab", "emspace", "enspace", "qmspace" -> { flushPendingBytes(); appendStyledText(" ") }
            "emdash" -> { flushPendingBytes(); appendStyledText("\u2014") }
            "endash" -> { flushPendingBytes(); appendStyledText("\u2013") }
            "lquote" -> { flushPendingBytes(); appendStyledText("\u2018") }
            "rquote" -> { flushPendingBytes(); appendStyledText("\u2019") }
            "ldblquote" -> { flushPendingBytes(); appendStyledText("\u201C") }
            "rdblquote" -> { flushPendingBytes(); appendStyledText("\u201D") }
            "bullet" -> { flushPendingBytes(); appendStyledText("\u2022") }
        }
    }

    private fun buildDocBlocks(paragraphs: List<ParsedParagraph>): List<DocBlock> {
        val multiRoman = paragraphs.count { isMultiCharRomanHeading(it.plainText.trim()) }
        val allowSingleIRoman = multiRoman > 0
        val out = ArrayList<DocBlock>(paragraphs.size)
        for (p in paragraphs) {
            val plain = p.plainText.trim()
            if (plain.isEmpty()) continue
            when {
                RE_SCENE_BREAK.matches(plain) -> out.add(DocBlock.SceneBreak)
                (p.outlineLevel != null && p.outlineLevel <= 1 && plain.length in 1..120) ||
                    isConservativeHeading(plain, allowSingleIRoman) -> out.add(DocBlock.Heading(plain))
                else -> addSplitParagraphs(out, p.runs)
            }
        }
        return out
    }

    private fun addSplitParagraphs(out: MutableList<DocBlock>, runs: List<StyledRun>) {
        val totalLen = runs.sumOf { it.text.length }
        if (totalLen <= MAX_PARAGRAPH_CHARS) {
            out.add(DocBlock.Paragraph(runs))
            return
        }
        var current = ArrayList<StyledRun>()
        var currentLen = 0
        for (run in runs) {
            var offset = 0
            while (offset < run.text.length) {
                val room = MAX_PARAGRAPH_CHARS - currentLen
                if (room <= 0) {
                    val trimmed = trimStyledRuns(current)
                    if (trimmed.isNotEmpty()) out.add(DocBlock.Paragraph(trimmed))
                    current = ArrayList(); currentLen = 0; continue
                }
                val takeEnd = minOf(offset + room, run.text.length)
                val splitAt = if (takeEnd < run.text.length && currentLen + (takeEnd - offset) >= MAX_PARAGRAPH_CHARS) {
                    val lastSpace = run.text.lastIndexOf(' ', takeEnd)
                    if (lastSpace > offset + room / 2) lastSpace else takeEnd
                } else takeEnd
                val piece = run.text.substring(offset, splitAt)
                if (piece.isNotEmpty()) {
                    current.add(StyledRun(piece, run.style))
                    currentLen += piece.length
                }
                offset = if (splitAt == takeEnd) takeEnd else splitAt + 1
            }
        }
        val trimmed = trimStyledRuns(current)
        if (trimmed.isNotEmpty()) out.add(DocBlock.Paragraph(trimmed))
    }

    private fun isConservativeHeading(line: String, allowSingleIRoman: Boolean): Boolean {
        if (line.length !in 1..100) return false
        if (line.endsWith(',') || line.endsWith(';')) return false
        if (RE_NUMBERED_HEADING.matches(line) || RE_STRUCTURAL_HEADING.matches(line)) return true
        val m = RE_ROMAN_HEADING.matchEntire(line)
        if (m != null) {
            val numeral = m.groupValues[1]
            if (numeral == "I") return allowSingleIRoman
            return isValidRomanNumeral(numeral)
        }
        return false
    }

    private fun isMultiCharRomanHeading(line: String): Boolean {
        val m = RE_ROMAN_HEADING.matchEntire(line) ?: return false
        val numeral = m.groupValues[1]
        return numeral.length >= 2 && isValidRomanNumeral(numeral)
    }

    private fun isValidRomanNumeral(s: String): Boolean =
        s.isNotEmpty() && s.length <= 7 &&
            Regex("""^M{0,3}(CM|CD|D?C{0,3})(XC|XL|L?X{0,3})(IX|IV|V?I{0,3})$""").matches(s)

    private fun deriveTitle(displayName: String?, infoTitle: String?, blocks: List<DocBlock>): String {
        val fromInfo = infoTitle?.trim()?.takeIf { it.isNotBlank() }
        if (fromInfo != null) return fromInfo.take(160)
        val fromFile = stripRtfExtension(displayName)?.trim()?.takeIf { it.isNotBlank() }
        if (fromFile != null) return fromFile
        val firstHeading = blocks.firstOrNull { it is DocBlock.Heading } as? DocBlock.Heading
        if (firstHeading != null) return firstHeading.title.take(120)
        val firstPara = blocks.firstOrNull { it is DocBlock.Paragraph } as? DocBlock.Paragraph
        if (firstPara != null) {
            val plain = firstPara.runs.joinToString("") { it.text }.trim()
            if (plain.length in 1..100) return plain
        }
        return "Без назви"
    }

    private fun buildChapters(blocks: List<DocBlock>, bookTitle: String): List<ChapterSpec> {
        val headingIndices = blocks.indices.filter { blocks[it] is DocBlock.Heading }
        var paragraphCounter = 0

        fun renderBlocksHtml(slice: List<DocBlock>, headingTitle: String?, headingAnchor: String): String =
            buildString {
                if (headingTitle != null) {
                    append("""  <h1 id="$headingAnchor">${xmlEscape(headingTitle)}</h1>""").append('\n')
                }
                for (block in slice) {
                    when (block) {
                        is DocBlock.Heading -> append("""  <h2>${xmlEscape(block.title)}</h2>""").append('\n')
                        is DocBlock.Paragraph -> {
                            paragraphCounter++
                            append("""  <p id="p-$paragraphCounter">""")
                            append(renderRunsHtml(block.runs))
                            append("</p>").append('\n')
                        }
                        DocBlock.SceneBreak -> append("""  <hr class="scene-break"/>""").append('\n')
                    }
                }
            }

        if (headingIndices.isEmpty()) {
            val body = renderBlocksHtml(blocks, headingTitle = bookTitle, headingAnchor = "ch-1")
            return listOf(ChapterSpec("ch0001", "ch0001.xhtml", bookTitle, "ch-1", body))
        }

        val chapters = ArrayList<ChapterSpec>()
        fun addChapter(title: String, slice: List<DocBlock>) {
            val idx = chapters.size + 1
            val id = "ch%04d".format(Locale.ROOT, idx)
            val anchorId = "ch-$idx"
            chapters.add(ChapterSpec(id, "$id.xhtml", title, anchorId, renderBlocksHtml(slice, title, anchorId)))
        }

        val firstHeadingIdx = headingIndices.first()
        if (firstHeadingIdx > 0) {
            val preBlocks = blocks.subList(0, firstHeadingIdx)
            if (preBlocks.any { it is DocBlock.Paragraph }) addChapter(bookTitle, preBlocks)
        }

        val effectiveHeadings = if (headingIndices.size > MAX_CHAPTERS) headingIndices.take(MAX_CHAPTERS) else headingIndices
        for (hPos in effectiveHeadings.indices) {
            val startIdx = effectiveHeadings[hPos]
            val endIdx = if (hPos + 1 < effectiveHeadings.size) effectiveHeadings[hPos + 1] else blocks.size
            val heading = blocks[startIdx] as DocBlock.Heading
            val bodySlice = if (startIdx + 1 < endIdx) blocks.subList(startIdx + 1, endIdx) else emptyList()
            addChapter(heading.title, bodySlice)
        }
        return chapters
    }

    private fun renderRunsHtml(runs: List<StyledRun>): String = buildString {
        for (run in runs) {
            if (run.text.isEmpty()) continue
            val st = run.style
            if (st.bold) append("<strong>")
            if (st.italic) append("<em>")
            if (st.underline) append("<u>")
            if (st.strike) append("<s>")
            if (st.superScript) append("<sup>")
            if (st.subScript) append("<sub>")
            append(xmlEscape(run.text))
            if (st.subScript) append("</sub>")
            if (st.superScript) append("</sup>")
            if (st.strike) append("</s>")
            if (st.underline) append("</u>")
            if (st.italic) append("</em>")
            if (st.bold) append("</strong>")
        }
    }

    private fun writeDeterministicEpub(
        outFile: File,
        source: ExtractedRtfSource,
        parsed: ParsedRtfDocument,
        displayName: String?,
        title: String,
        language: String,
        chapters: List<ChapterSpec>,
    ) {
        val escapedTitle = xmlEscape(title)
        val escapedLang = xmlEscape(language)
        val authorTag = parsed.author?.takeIf { it.isNotBlank() }?.let {
            "\n    <dc:creator>${xmlEscape(it)}</dc:creator>"
        }.orEmpty()

        val manifestXml = buildString {
            append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            for (ch in chapters) {
                append("""    <item id="${xmlEscape(ch.id)}" href="${xmlEscape(ch.href)}" media-type="application/xhtml+xml"/>""").append('\n')
            }
        }
        val spineXml = buildString {
            for (ch in chapters) append("""    <itemref idref="${xmlEscape(ch.id)}"/>""").append('\n')
        }

        val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:rtf:${source.sourceSha256}</dc:identifier>
    <dc:title>$escapedTitle</dc:title>$authorTag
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
            for (ch in chapters) append("""<li><a href="${xmlEscape(ch.href)}">${xmlEscape(ch.title)}</a></li>""").append('\n')
            append("""</ol></nav></body></html>""")
        }

        val skippedJson = parsed.skippedDestinations.joinToString(",") { jsonString(it) }
        val sourceMetaJson = buildString {
            append('{')
            append(""""sourceFormat":"rtf",""")
            append(""""sourceSha256":${jsonString(source.sourceSha256)},""")
            append(""""charset":${jsonString(parsed.charsetName)},""")
            if (parsed.codePage != null) append(""""codePage":${parsed.codePage},""")
            append(""""originalFileName":${jsonString(displayName ?: "")},""")
            append(""""chapterCount":${chapters.size},""")
            append(""""paragraphCount":${parsed.paragraphs.size},""")
            append(""""skippedDestinations":[$skippedJson]""")
            append('}')
        }

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            fun putBytes(name: String, bytes: ByteArray) {
                val entry = ZipEntry(name).apply { time = 0L }
                zos.putNextEntry(entry); zos.write(bytes); zos.closeEntry()
            }
            fun putText(name: String, text: String) = putBytes(name, text.toByteArray(Charsets.UTF_8))

            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED; time = 0L
                size = mimeBytes.size.toLong(); compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry); zos.write(mimeBytes); zos.closeEntry()

            putText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            putBytes(SOURCE_ENTRY_PATH, source.rawBytes)
            putText(SOURCE_META_ENTRY_PATH, sourceMetaJson)
            putText("OEBPS/package.opf", opfXml)
            putText("OEBPS/nav.xhtml", navXml)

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

    private fun trimStyledRuns(runs: List<StyledRun>): List<StyledRun> {
        if (runs.isEmpty()) return emptyList()
        val normalized = ArrayList<StyledRun>(runs.size)
        for (run in runs) {
            val cleaned = collapseSpacesPreserveEdges(run.text)
            if (cleaned.isEmpty()) continue
            val lastIdx = normalized.lastIndex
            if (lastIdx >= 0 && normalized[lastIdx].style == run.style) {
                normalized[lastIdx] = StyledRun(normalized[lastIdx].text + cleaned, run.style)
            } else {
                normalized.add(StyledRun(cleaned, run.style))
            }
        }
        while (normalized.isNotEmpty()) {
            val trimmed = normalized[0].text.trimStart()
            if (trimmed.isEmpty()) normalized.removeAt(0)
            else { normalized[0] = normalized[0].copy(text = trimmed); break }
        }
        while (normalized.isNotEmpty()) {
            val lastIdx = normalized.lastIndex
            val trimmed = normalized[lastIdx].text.trimEnd()
            if (trimmed.isEmpty()) normalized.removeAt(lastIdx)
            else { normalized[lastIdx] = normalized[lastIdx].copy(text = trimmed); break }
        }
        return normalized
    }

    private fun collapseSpacesPreserveEdges(s: String): String {
        val sb = StringBuilder(s.length)
        var prevSpace = false
        for (ch in s) {
            if (ch == ' ' || ch == '\t') {
                if (!prevSpace) { sb.append(' '); prevSpace = true }
            } else { sb.append(ch); prevSpace = false }
        }
        return sb.toString()
    }

    private fun collapseInlineSpaces(s: String): String = collapseSpacesPreserveEdges(s).trim()

    private fun decodeBytesReplacing(bytes: ByteArray, charset: Charset): String {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun detectLanguage(text: String): String {
        var cyrillicCount = 0; var ukSpecificCount = 0
        val limit = minOf(text.length, 32_768)
        for (i in 0 until limit) {
            val ch = text[i]
            if (ch in UKRAINIAN_SPECIFIC) { ukSpecificCount++; cyrillicCount++ }
            else if (ch in '\u0400'..'\u04FF') cyrillicCount++
        }
        return when {
            ukSpecificCount > 0 -> "uk"
            cyrillicCount > 10 -> "ru"
            else -> "en"
        }
    }

    private fun stripRtfExtension(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return if (base.endsWith(".rtf", ignoreCase = true)) base.dropLast(4) else base
    }

    private fun isAsciiWhitespace(b: Int): Boolean = b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code
    private fun isAsciiLetter(b: Int): Boolean = (b in 'a'.code..'z'.code) || (b in 'A'.code..'Z'.code)
    private fun isAsciiDigit(b: Int): Boolean = b in '0'.code..'9'.code
    private fun hexDigit(b: Int): Int = when (b) {
        in '0'.code..'9'.code -> b - '0'.code
        in 'a'.code..'f'.code -> 10 + (b - 'a'.code)
        in 'A'.code..'F'.code -> 10 + (b - 'A'.code)
        else -> -1
    }
    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun xmlEscape(value: String): String = buildString(value.length) {
        value.codePoints().forEachOrdered { code ->
            when (code) {
                '&'.code -> append("&amp;"); '<'.code -> append("&lt;"); '>'.code -> append("&gt;"); '"'.code -> append("&quot;")
                9, 10, 13, in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> appendCodePoint(code)
            }
        }
    }
    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
