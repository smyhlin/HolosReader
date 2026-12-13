package com.holos.reader.tts

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.util.BoundedJson
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal

/**
 * Versioned narration timing contract (#222, HolosReaderServer #30).
 *
 * Additive and backward-compatible with v2 offline WAV caches and v1 server capabilities:
 * - Legacy servers omitting `timing` default to [TimingCapability.BLOCK_LEGACY].
 * - Earlier v2 WAV generations without a `.timing.v1.json` sidecar remain fully playable.
 * - Play (`live`) and Save (`offline`) advertise and parse timing granularity independently.
 * - Untrustworthy or invalid per-block word spans fall back cleanly to block-only highlighting
 *   without invalidating the verified audio cache or neighboring timed blocks.
 */
enum class TimingGranularity(val wireName: String) {
    BLOCK("block"),
    SENTENCE("sentence"),
    WORD("word");

    companion object {
        fun fromWire(value: String?): TimingGranularity? = when (value) {
            "block" -> BLOCK
            "sentence" -> SENTENCE
            "word" -> WORD
            else -> null
        }
    }
}

/**
 * Runtime provenance of the active narration highlight so callers and diagnostics can distinguish
 * validated sidecar tracks from estimated word timelines and block-only output.
 */
enum class TimingSource(val wireName: String) {
    VALIDATED_WORD("validated_word"),
    VALIDATED_SENTENCE("validated_sentence"),
    BLOCK_ONLY("block_only"),
    ESTIMATED_FALLBACK("estimated_fallback");

    companion object {
        fun forTrack(track: BlockTimingTrack?, hasEstimatedTimeline: Boolean): TimingSource = when {
            track != null && track.granularity == TimingGranularity.WORD && track.spans.isNotEmpty() ->
                VALIDATED_WORD
            track != null && track.granularity == TimingGranularity.SENTENCE && track.spans.isNotEmpty() ->
                VALIDATED_SENTENCE
            track != null -> BLOCK_ONLY
            hasEstimatedTimeline -> ESTIMATED_FALLBACK
            else -> BLOCK_ONLY
        }
    }
}

data class TimingCapability(
    val version: Int,
    val granularity: TimingGranularity,
    val coordinateSpace: String = COORDINATE_SPACE_PRESENTATION_FRAMES,
    val textUnits: String = TEXT_UNITS_UTF16_ORIGINAL,
    val sidecar: String? = null,
    val wireFormat: String? = null,
) {
    val supportsLiveFramedTiming: Boolean
        get() = version >= CURRENT_VERSION &&
            wireFormat == LIVE_WIRE_FORMAT_FRAMED_V1 &&
            granularity != TimingGranularity.BLOCK

    companion object {
        const val CURRENT_VERSION = 1
        const val COORDINATE_SPACE_PRESENTATION_FRAMES = "decoded_presentation_frames"
        const val TEXT_UNITS_UTF16_ORIGINAL = "utf16_original"
        const val TEXT_UNITS_UTF16_PREPARED = "utf16_prepared"
        const val DEFAULT_SIDECAR_NAME = "chapter.wav.timing.v1.json"
        const val LIVE_WIRE_FORMAT_FRAMED_V1 = "framed-v1"
        const val LIVE_TIMED_MEDIA_TYPE = "application/vnd.holos.timed-audio.v1"
        const val LIVE_FRAME_AUDIO = 0x01
        const val LIVE_FRAME_TIMING_SPAN = 0x02
        const val LIVE_FRAME_TIMING_END = 0x03

        val BLOCK_LEGACY = TimingCapability(
            version = 0,
            granularity = TimingGranularity.BLOCK,
        )

        fun fromMap(raw: Map<*, *>?): TimingCapability {
            if (raw == null) return BLOCK_LEGACY
            val version = runCatching { (raw["version"] as? BigDecimal)?.intValueExact() }.getOrNull()
                ?: return BLOCK_LEGACY
            if (version < 1) return BLOCK_LEGACY
            val granularity = TimingGranularity.fromWire(raw["granularity"] as? String)
                ?: TimingGranularity.BLOCK
            val coord = (raw["coordinateSpace"] as? String)?.takeIf { it.isNotBlank() }
                ?: COORDINATE_SPACE_PRESENTATION_FRAMES
            val units = (raw["textUnits"] as? String)?.takeIf { it.isNotBlank() }
                ?: TEXT_UNITS_UTF16_ORIGINAL
            val sidecar = (raw["sidecar"] as? String)?.takeIf { it.isNotBlank() }
            val wireFormat = (raw["wireFormat"] as? String)?.takeIf { it.isNotBlank() }
            return TimingCapability(
                version = version,
                granularity = granularity,
                coordinateSpace = coord,
                textUnits = units,
                sidecar = sidecar,
                wireFormat = wireFormat,
            )
        }
    }
}

data class LiveTimingSpanEvent(
    val version: Int,
    val granularity: TimingGranularity,
    val textUnits: String,
    val sampleRate: Int,
    val utf16Start: Int,
    val utf16End: Int,
    val startFrame: Long,
    val endFrame: Long,
)

data class LiveTimingEndEvent(
    val version: Int,
    val granularity: TimingGranularity,
    val textUnits: String,
    val sampleRate: Int,
    val speechFrames: Long,
    val breakFrames: Long,
    val totalFrames: Long,
    val spanCount: Int,
    val preSkip48k: Int? = null,
    val opusOutputSampleRate: Int? = null,
)

object LiveTimingFrameParser {
    private fun Map<*, *>.exactInt(key: String): Int? =
        runCatching { (this[key] as? BigDecimal)?.intValueExact() }.getOrNull()

    private fun Map<*, *>.exactLong(key: String): Long? =
        runCatching { (this[key] as? BigDecimal)?.longValueExact() }.getOrNull()

    fun parseSpan(json: String): LiveTimingSpanEvent? {
        val root = runCatching { BoundedJson(json).read() }.getOrNull() ?: return null
        val version = root.exactInt("version") ?: return null
        val gran = TimingGranularity.fromWire(root["granularity"] as? String) ?: return null
        val textUnits = (root["textUnits"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val sampleRate = root.exactInt("sampleRate") ?: return null
        val utf16Start = root.exactInt("utf16Start") ?: return null
        val utf16End = root.exactInt("utf16End") ?: return null
        val startFrame = root.exactLong("startFrame") ?: return null
        val endFrame = root.exactLong("endFrame") ?: return null
        if (version != TimingCapability.CURRENT_VERSION || sampleRate <= 0) return null
        if (utf16Start < 0 || utf16End <= utf16Start) return null
        if (startFrame < 0L || endFrame <= startFrame) return null
        return LiveTimingSpanEvent(version, gran, textUnits, sampleRate, utf16Start, utf16End, startFrame, endFrame)
    }

    fun parseEnd(json: String): LiveTimingEndEvent? {
        val root = runCatching { BoundedJson(json).read() }.getOrNull() ?: return null
        val version = root.exactInt("version") ?: return null
        val gran = TimingGranularity.fromWire(root["granularity"] as? String) ?: return null
        val textUnits = (root["textUnits"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val sampleRate = root.exactInt("sampleRate") ?: return null
        val speechFrames = root.exactLong("speechFrames") ?: return null
        val breakFrames = root.exactLong("breakFrames") ?: return null
        val totalFrames = root.exactLong("totalFrames") ?: return null
        val spanCount = root.exactInt("spanCount") ?: return null
        val preSkip48k = if (root.containsKey("preSkip48k")) root.exactInt("preSkip48k") ?: return null else null
        val opusOut = if (root.containsKey("opusOutputSampleRate")) root.exactInt("opusOutputSampleRate") ?: return null else null
        if (version != TimingCapability.CURRENT_VERSION || sampleRate <= 0) return null
        if (speechFrames < 0L || breakFrames < 0L || totalFrames != speechFrames + breakFrames || spanCount < 0) return null
        if (preSkip48k != null && preSkip48k < 0) return null
        return LiveTimingEndEvent(version, gran, textUnits, sampleRate, speechFrames, breakFrames, totalFrames, spanCount, preSkip48k, opusOut)
    }
}

/**
 * Demultiplexes a `framed-v1` live narration stream (`[u8 type][u32be len][payload]`):
 * exposes `0x01` audio payloads directly as an [InputStream] (transparent to both PCM16LE and
 * [com.holos.reader.remote.OggOpusLiveDecoder]), while dispatching `0x02` span and `0x03` end
 * JSON metadata frames in real time.
 */
class LiveTimedFrameDemuxInputStream(
    private val raw: InputStream,
    private val checkCancelled: () -> Unit = {},
    private val onSpanFrame: (String) -> Unit,
    private val onEndFrame: (String) -> Unit,
) : InputStream() {
    companion object {
        private const val MAX_METADATA_FRAME_BYTES = 65_536
    }

    private var audioRemaining = 0L
    private var eof = false
    var sawTimingEndFrame: Boolean = false
        private set
    private val hdr = ByteArray(5)
    private val singleByte = ByteArray(1)

    override fun read(): Int {
        val n = read(singleByte, 0, 1)
        return if (n < 0) -1 else (singleByte[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (audioRemaining == 0L) {
            if (eof) return -1
            checkCancelled()
            if (!readNextFrameHeader()) {
                eof = true
                return -1
            }
        }
        val toRead = minOf(len.toLong(), audioRemaining).toInt()
        checkCancelled()
        val n = raw.read(b, off, toRead)
        if (n < 0) throw EOFException("Truncated live audio frame payload")
        audioRemaining -= n.toLong()
        return n
    }

    fun drainTrailingMetadata() {
        while (!eof) {
            checkCancelled()
            if (!readNextFrameHeader()) {
                eof = true
                return
            }
            if (audioRemaining > 0L) {
                throw IOException("Unexpected audio frame while draining trailing metadata")
            }
        }
    }

    private fun readNextFrameHeader(): Boolean {
        val first = raw.read()
        if (first < 0) return false
        hdr[0] = first.toByte()
        readFully(hdr, 1, 4)
        val type = hdr[0].toInt() and 0xFF
        val len = ((hdr[1].toLong() and 0xFFL) shl 24) or
            ((hdr[2].toLong() and 0xFFL) shl 16) or
            ((hdr[3].toLong() and 0xFFL) shl 8) or
            (hdr[4].toLong() and 0xFFL)
        return when (type) {
            TimingCapability.LIVE_FRAME_AUDIO -> {
                audioRemaining = len
                true
            }
            TimingCapability.LIVE_FRAME_TIMING_SPAN,
            TimingCapability.LIVE_FRAME_TIMING_END -> {
                if (len > MAX_METADATA_FRAME_BYTES) {
                    throw IOException("Live timing metadata frame too large: $len")
                }
                val buf = ByteArray(len.toInt())
                readFully(buf, 0, buf.size)
                val text = String(buf, Charsets.UTF_8)
                if (type == TimingCapability.LIVE_FRAME_TIMING_SPAN) {
                    onSpanFrame(text)
                } else {
                    sawTimingEndFrame = true
                    onEndFrame(text)
                }
                true
            }
            else -> throw IOException("Unknown live frame type: $type")
        }
    }

    private fun readFully(dst: ByteArray, off: Int, len: Int) {
        var pos = off
        var rem = len
        while (rem > 0) {
            checkCancelled()
            val n = raw.read(dst, pos, rem)
            if (n < 0) throw EOFException("Truncated live frame")
            pos += n
            rem -= n
        }
    }
}

data class TimedTextSpan(
    val utf16Start: Int,
    val utf16End: Int,
    val startFrame: Long,
    val endFrame: Long,
)

data class BlockTimingTrack(
    val blockId: Int,
    val granularity: TimingGranularity,
    val startFrame: Long,
    val speechFrames: Long,
    val spans: List<TimedTextSpan>,
)

data class ValidatedChapterTiming(
    val version: Int,
    val generation: String,
    val sampleRate: Int,
    val dataBytes: Long,
    val blocks: List<BlockTimingTrack>,
    val textUnits: String = TimingCapability.TEXT_UNITS_UTF16_ORIGINAL,
) {
    val blocksById: Map<Int, BlockTimingTrack> = blocks.associateBy { it.blockId }
}

data class ActiveHighlight(
    val blockId: Int,
    val wordStart: Int?,
    val wordEnd: Int?,
    val granularity: TimingGranularity,
)

data class MappedOriginalToken(
    val origUtf16Start: Int,
    val origUtf16End: Int,
    val originalSlice: String,
    val normalizedWords: List<String>,
)

/**
 * Maps original authored Ukrainian UTF-16 ranges through [UkrainianTextNormalizer] so expanded
 * numbers, dates, times, ranks, combining accents (`\u0301` / inline `+`), repeated words, and
 * punctuation map deterministically back to the exact original UTF-16 offsets.
 */
object UkrainianTextSpanMapper {

    // Matches a lexical/numeric/symbolic source token (dates like 22.08.2025 or 12.2027,
    // times 15:30 or 12:30:45, grouped/signed decimals/currencies/percents/degrees like 1 000,
    // −12,5 °C, -12,50₴, -$100, +€50, +2%, +50, ranks like S+/F0/B2, star ratings 5★,
    // inline stress Му+дрого, combining acute/grave accents Му́дрого / Вѐликого).
    private val RE_SOURCE_TOKEN = Regex(
        """\p{Nd}{1,2}\.\p{Nd}{1,2}\.\p{Nd}{2,4}|\p{Nd}{1,2}\.\p{Nd}{4}|\p{Nd}{1,2}:\p{Nd}{2}(?::\p{Nd}{2})?|""" +
            """\p{Nd}+\s*[★⭐✪✦]|[★⭐✪✦]+[☆✧]*|""" +
            """(?:(?<![A-Za-z\u00C0-\u024FА-ЩЬЮЯҐЄІЇа-щьюяґєії\p{Nd}])[+±\-−])?(?:[$€₴£¥₩₿]\s*)?\p{Nd}+(?:[\u00A0\u202F ]\p{Nd}{3})*(?:[.,]\p{Nd}+)?(?:\s*(?:[$€₴£¥₩₿%‰]|°\s*[CcFfСс]?))(?![A-Za-z\u00C0-\u024FА-ЩЬЮЯҐЄІЇа-щьюяґєії\p{Nd}])|""" +
            """(?:(?<![A-Za-z\u00C0-\u024FА-ЩЬЮЯҐЄІЇа-щьюяґєії\p{Nd}])[+±\-−])(?:[$€₴£¥₩₿]\s*)?\p{Nd}+(?:[\u00A0\u202F ]\p{Nd}{3})*(?:[.,]\p{Nd}+)?|""" +
            """[$€₴£¥₩₿]\s*\p{Nd}+(?:[\u00A0\u202F ]\p{Nd}{3})*(?:[.,]\p{Nd}+)?|""" +
            """\p{Nd}{1,3}(?:[\u00A0\u202F ]\p{Nd}{3})+(?:[.,]\p{Nd}+)?|""" +
            """\p{Nd}+[.,]\p{Nd}+|""" +
            """#\p{Nd}+|""" +
            """[A-Za-z\u00C0-\u024F\u1E00-\u1EFFА-ЩЬЮЯҐЄІЇа-щьюяґєії\p{Nd}\u0300\u0301]+(?:['’ʼ`+\-][A-Za-z\u00C0-\u024F\u1E00-\u1EFFА-ЩЬЮЯҐЄІЇа-щьюяґєії\p{Nd}\u0300\u0301]+)*[+-]?|""" +
            """(?:[≠≈≤≥÷∞√²³№§©™↑↓←⇐↔→⇒✓✔☑✗✘☒☆✧★⭐✪✦⚔⚡❄❤♥⚠&=<>@]|🛡|🔥|💀|👑|💎)\uFE0F?"""
    )

    private val RE_NORMALIZED_WORD = Regex("""[\p{L}\p{N}\p{M}]+(?:['’ʼ`-][\p{L}\p{N}\p{M}]+)*""")

    private const val COMBINING_ACUTE = '\u0301'
    private const val COMBINING_GRAVE = '\u0300'
    private const val CYRILLIC_CONTEXT_PROBE = "слово"

    private fun hasCyrillic(text: String): Boolean = text.any { it in '\u0400'..'\u04FF' }

    private fun normalizeToken(slice: String, cyrillicContext: Boolean): List<String> {
        if (cyrillicContext && !hasCyrillic(slice)) {
            val probeNorm = extractWords(
                UkrainianTextNormalizer.normalize("$CYRILLIC_CONTEXT_PROBE $slice", ensureTerminalPunctuation = false)
            )
            if (probeNorm.size > 1 && canonicalWord(probeNorm[0]) == CYRILLIC_CONTEXT_PROBE) {
                return probeNorm.subList(1, probeNorm.size)
            }
        }
        return extractWords(UkrainianTextNormalizer.normalize(slice, ensureTerminalPunctuation = false))
    }

    private fun isSpaceGap(original: String, from: Int, to: Int): Boolean {
        if (to <= from) return false
        for (idx in from until to) {
            val ch = original[idx]
            if (ch != ' ' && ch != '\t') return false
        }
        return true
    }

    fun mapOriginalToNormalized(original: String): List<MappedOriginalToken> {
        if (original.isBlank()) return emptyList()
        val matches = RE_SOURCE_TOKEN.findAll(original).toList()
        if (matches.isEmpty()) return emptyList()
        val cyrillicContext = hasCyrillic(original) || original.any { it in "₴%‰°" }

        val out = ArrayList<MappedOriginalToken>(matches.size)
        var i = 0
        while (i < matches.size) {
            val m = matches[i]
            val start = m.range.first
            val end = m.range.last + 1
            val slice = original.substring(start, end)

            // Preserve context-sensitive pairs such as "ранг S+" or "Розділ IV"
            if (i + 1 < matches.size && isContextHead(slice)) {
                val next = matches[i + 1]
                if (isSpaceGap(original, end, next.range.first)) {
                    val nextSlice = original.substring(next.range.first, next.range.last + 1)
                    val combinedWords = normalizeToken("$slice $nextSlice", cyrillicContext)
                    val headWords = normalizeToken(slice, cyrillicContext)
                    if (combinedWords.size > headWords.size && headWords.isNotEmpty()) {
                        out.add(MappedOriginalToken(start, end, slice, headWords))
                        out.add(
                            MappedOriginalToken(
                                next.range.first,
                                next.range.last + 1,
                                nextSlice,
                                combinedWords.subList(headWords.size, combinedWords.size),
                            )
                        )
                        i += 2
                        continue
                    }
                }
            }

            // Preserve context-sensitive numeric/date declensions (e.g. "На 3 поверсі", "15 жовтня", "У 2077 році", "до 12.2027")
            if (slice.codePoints().anyMatch(Character::isDigit) && cyrillicContext) {
                var contextualWords: List<String>? = null
                if (i > 0 && i + 1 < matches.size &&
                    isSpaceGap(original, matches[i - 1].range.last + 1, start) &&
                    isSpaceGap(original, end, matches[i + 1].range.first)
                ) {
                    val prevSlice = original.substring(matches[i - 1].range.first, matches[i - 1].range.last + 1)
                    val nextSlice = original.substring(matches[i + 1].range.first, matches[i + 1].range.last + 1)
                    val prevW = normalizeToken(prevSlice, cyrillicContext)
                    val nextW = normalizeToken(nextSlice, cyrillicContext)
                    val triW = normalizeToken("$prevSlice $slice $nextSlice", cyrillicContext)
                    if (prevW.isNotEmpty() && nextW.isNotEmpty() && triW.size > prevW.size + nextW.size &&
                        prevW.indices.all { canonicalWord(triW[it]) == canonicalWord(prevW[it]) } &&
                        nextW.indices.all {
                            canonicalWord(triW[triW.size - nextW.size + it]) == canonicalWord(nextW[it])
                        }
                    ) {
                        contextualWords = triW.subList(prevW.size, triW.size - nextW.size)
                    }
                }
                if (contextualWords == null && i + 1 < matches.size &&
                    isSpaceGap(original, end, matches[i + 1].range.first)
                ) {
                    val nextSlice = original.substring(matches[i + 1].range.first, matches[i + 1].range.last + 1)
                    val nextW = normalizeToken(nextSlice, cyrillicContext)
                    val pairW = normalizeToken("$slice $nextSlice", cyrillicContext)
                    if (nextW.isNotEmpty() && pairW.size > nextW.size &&
                        nextW.indices.all {
                            canonicalWord(pairW[pairW.size - nextW.size + it]) == canonicalWord(nextW[it])
                        }
                    ) {
                        contextualWords = pairW.subList(0, pairW.size - nextW.size)
                    }
                }
                if (contextualWords == null && i > 0 &&
                    isSpaceGap(original, matches[i - 1].range.last + 1, start)
                ) {
                    val prevSlice = original.substring(matches[i - 1].range.first, matches[i - 1].range.last + 1)
                    val prevW = normalizeToken(prevSlice, cyrillicContext)
                    val pairW = normalizeToken("$prevSlice $slice", cyrillicContext)
                    if (prevW.isNotEmpty() && pairW.size > prevW.size &&
                        prevW.indices.all { canonicalWord(pairW[it]) == canonicalWord(prevW[it]) }
                    ) {
                        contextualWords = pairW.subList(prevW.size, pairW.size)
                    }
                }
                if (contextualWords != null && contextualWords.isNotEmpty()) {
                    out.add(MappedOriginalToken(start, end, slice, contextualWords))
                    i++
                    continue
                }
            }

            val normWords = normalizeToken(slice, cyrillicContext)
            if (normWords.isNotEmpty()) {
                out.add(MappedOriginalToken(start, end, slice, normWords))
            }
            i++
        }
        return reconcileWithFullNormalization(original, out)
    }

    /**
     * When sentence-level normalization rules (e.g. "Термін дії до 12.2027.") depend on wider
     * context than a single token or neighbor pair, reconciles single-token mismatches against
     * the full normalized word sequence while preserving exact original UTF-16 token boundaries.
     */
    private fun reconcileWithFullNormalization(
        original: String,
        tokens: List<MappedOriginalToken>,
    ): List<MappedOriginalToken> {
        if (tokens.isEmpty()) return tokens
        val fullWords = extractWords(UkrainianTextNormalizer.normalize(original, ensureTerminalPunctuation = false))
        val flatTokens = tokens.flatMap { it.normalizedWords }
        if (flatTokens.size == fullWords.size &&
            flatTokens.indices.all { canonicalWord(flatTokens[it]) == canonicalWord(fullWords[it]) }
        ) {
            return tokens
        }
        val reconciled = ArrayList<MappedOriginalToken>(tokens.size)
        var cursor = 0
        for (idx in tokens.indices) {
            val tok = tokens[idx]
            val n = tok.normalizedWords.size
            if (cursor + n <= fullWords.size &&
                (0 until n).all { canonicalWord(fullWords[cursor + it]) == canonicalWord(tok.normalizedWords[it]) }
            ) {
                reconciled.add(tok.copy(normalizedWords = fullWords.subList(cursor, cursor + n)))
                cursor += n
                continue
            }
            val endPos = if (idx + 1 >= tokens.size) {
                fullWords.size
            } else {
                val nextWords = tokens[idx + 1].normalizedWords
                var found = -1
                var scan = cursor + 1
                while (scan + nextWords.size <= fullWords.size) {
                    if (nextWords.indices.all { canonicalWord(fullWords[scan + it]) == canonicalWord(nextWords[it]) }) {
                        found = scan
                        break
                    }
                    scan++
                }
                found
            }
            if (endPos > cursor) {
                reconciled.add(tok.copy(normalizedWords = fullWords.subList(cursor, endPos)))
                cursor = endPos
            } else {
                return tokens
            }
        }
        return if (cursor == fullWords.size) reconciled else tokens
    }

    /**
     * Projects an ordered list of normalized-word frame spans `(normalizedWord, startFrame..endFrame)`
     * back onto the original authored UTF-16 ranges, merging multi-word expansions (such as dates
     * or letter ranks) onto their single original source token while preserving monotonicity.
     */
    fun projectNormalizedTimings(
        original: String,
        normalizedTimings: List<Pair<String, LongRange>>,
    ): List<TimedTextSpan>? {
        val mapped = mapOriginalToNormalized(original)
        if (mapped.isEmpty() || normalizedTimings.isEmpty()) return null

        val out = ArrayList<TimedTextSpan>(mapped.size)
        var cursor = 0
        var prevEndFrame = 0L

        for (token in mapped) {
            val expectedCount = token.normalizedWords.size
            if (cursor + expectedCount > normalizedTimings.size) return null

            var tokenStart = Long.MAX_VALUE
            var tokenEnd = 0L
            for (k in 0 until expectedCount) {
                val (spokenWord, frameRange) = normalizedTimings[cursor + k]
                if (canonicalWord(spokenWord) != canonicalWord(token.normalizedWords[k])) {
                    return null
                }
                if (frameRange.last <= frameRange.first) return null
                if (frameRange.first < prevEndFrame) return null
                if (frameRange.first < tokenStart) tokenStart = frameRange.first
                if (frameRange.last > tokenEnd) tokenEnd = frameRange.last
                prevEndFrame = frameRange.last
            }
            cursor += expectedCount
            out.add(TimedTextSpan(token.origUtf16Start, token.origUtf16End, tokenStart, tokenEnd))
        }
        if (cursor != normalizedTimings.size) return null
        return out
    }

    /**
     * Projects server-emitted spans whose UTF-16 ranges reference the prepared (`reader-prepared-v1`)
     * block text back onto exact UTF-16 ranges in the original authored [original] text.
     *
     * Handles expanded numbers, dates, times, ranks, combining accents, repeated words, and
     * multi-segment blocks deterministically. Returns `null` if any span cannot be cleanly mapped
     * so the caller can fall back honestly to block-only highlighting.
     */
    fun projectPreparedSpansToOriginal(
        original: String,
        prepared: String,
        preparedSpans: List<TimedTextSpan>,
    ): List<TimedTextSpan>? {
        if (original.isEmpty() || prepared.isEmpty() || preparedSpans.isEmpty()) return null
        if (prepared == original) {
            return if (preparedSpans.all { it.utf16Start >= 0 && it.utf16End > it.utf16Start && it.utf16End <= original.length }) {
                preparedSpans
            } else {
                null
            }
        }

        val mapped = mapOriginalToNormalized(original)
        if (mapped.isEmpty()) return null

        val prepWordMatches = RE_NORMALIZED_WORD.findAll(prepared).toList()
        if (prepWordMatches.isEmpty()) return null

        data class TokenPrepRange(
            val token: MappedOriginalToken,
            val prepStart: Int,
            val prepEnd: Int,
        )

        val aligned = ArrayList<TokenPrepRange>(mapped.size)
        var cursor = 0
        for (tok in mapped) {
            val expected = tok.normalizedWords
            if (expected.isEmpty()) continue
            if (cursor + expected.size > prepWordMatches.size) return null
            var tokPrepStart = Int.MAX_VALUE
            var tokPrepEnd = 0
            for (k in expected.indices) {
                val m = prepWordMatches[cursor + k]
                if (canonicalWord(m.value) != canonicalWord(expected[k])) {
                    return null
                }
                if (m.range.first < tokPrepStart) tokPrepStart = m.range.first
                if (m.range.last + 1 > tokPrepEnd) tokPrepEnd = m.range.last + 1
            }
            cursor += expected.size
            aligned.add(TokenPrepRange(tok, tokPrepStart, tokPrepEnd))
        }
        if (cursor != prepWordMatches.size || aligned.isEmpty()) return null

        val out = ArrayList<TimedTextSpan>(preparedSpans.size)
        var prevEndFrame = 0L
        var prevOrigEnd = 0
        for (sp in preparedSpans) {
            if (sp.utf16Start < 0 || sp.utf16End <= sp.utf16Start || sp.utf16End > prepared.length) return null
            if (sp.endFrame <= sp.startFrame || sp.startFrame < prevEndFrame) return null

            var firstIdx = -1
            var lastIdx = -1
            for (i in aligned.indices) {
                val r = aligned[i]
                if (r.prepStart < sp.utf16End && r.prepEnd > sp.utf16Start) {
                    // Reject ambiguous partial overlap where one mapped token straddles a span boundary.
                    if (r.prepStart < sp.utf16Start || r.prepEnd > sp.utf16End) return null
                    if (firstIdx < 0) firstIdx = i
                    lastIdx = i
                }
            }
            if (firstIdx < 0 || lastIdx < firstIdx) return null

            val origStart = aligned[firstIdx].token.origUtf16Start
            var origEnd = aligned[lastIdx].token.origUtf16End
            val nextLimit = if (lastIdx + 1 < aligned.size) aligned[lastIdx + 1].token.origUtf16Start else original.length
            while (origEnd < nextLimit && original[origEnd] in ".!?…,;:»”)]\"") {
                origEnd++
            }
            if (origStart < prevOrigEnd || origEnd <= origStart || origEnd > original.length) return null
            out.add(TimedTextSpan(origStart, origEnd, sp.startFrame, sp.endFrame))
            prevEndFrame = sp.endFrame
            prevOrigEnd = origEnd
        }
        return out
    }

    fun scaleFrame(frame: Long, fromRate: Int, toRate: Int): Long {
        require(fromRate > 0 && toRate > 0 && frame >= 0L)
        if (fromRate == toRate) return frame
        return (frame * toRate.toLong()) / fromRate.toLong()
    }

    /**
     * Computes exact decoded presentation frame count for an RFC 7845 Ogg Opus stream after
     * stripping [preSkip48k] at 48 kHz and trimming trailing padding at [finalGranulePos48k].
     */
    fun opusPresentationFrames(
        finalGranulePos48k: Long,
        preSkip48k: Int,
        targetSampleRate: Int,
    ): Long {
        require(targetSampleRate == 24000 || targetSampleRate == 48000)
        val presented48k = (finalGranulePos48k - preSkip48k.toLong()).coerceAtLeast(0L)
        return scaleFrame(presented48k, 48000, targetSampleRate)
    }

    private fun extractWords(text: String): List<String> =
        RE_NORMALIZED_WORD.findAll(text).map { it.value }.toList()

    private fun canonicalWord(word: String): String =
        word.replace(COMBINING_ACUTE.toString(), "")
            .replace(COMBINING_GRAVE.toString(), "")
            .replace('’', '\'')
            .replace('ʼ', '\'')
            .replace('`', '\'')
            .lowercase()

    private fun isContextHead(token: String): Boolean {
        val lower = token.lowercase()
            .replace(COMBINING_ACUTE.toString(), "")
            .replace(COMBINING_GRAVE.toString(), "")
        return lower.startsWith("ранг") || lower.startsWith("ранз") ||
            lower.startsWith("розділ") || lower.startsWith("глав") ||
            lower.startsWith("том") || lower.startsWith("частин") ||
            lower.startsWith("рівен") || lower.startsWith("рівн") ||
            lower.startsWith("навичк")
    }
}

/**
 * Strict parser, validator, and serializer for optional `chapter.wav.timing.v1.json` sidecars.
 */
object OfflineTimingSidecar {

    const val SIDECAR_SUFFIX = ".timing.v1.json"
    private val RE_REMOTE_CACHE_WAV = Regex("""^.+_ch\d+_[0-9a-f]{40}([0-9a-f]{40})\.wav$""")

    fun sidecarFileFor(wavFile: File): File = File(wavFile.path + SIDECAR_SUFFIX)

    /**
     * Extracts the 40-char lowercase hex generation hash from a remote chapter cache WAV filename
     * (`<bookId>_ch<N>_<prefix40><generation40>.wav`), or returns `null` for local on-device WAVs.
     */
    fun extractRemoteGenerationFromFilename(wavFile: File): String? =
        RE_REMOTE_CACHE_WAV.matchEntire(wavFile.name)?.groupValues?.get(1)

    fun loadForValidatedChapter(
        validated: OfflineAudioCache.ValidatedChapter,
        blocks: List<ReaderBlock>,
        expectedGeneration: String? = null,
    ): ValidatedChapterTiming? {
        val file = sidecarFileFor(validated.wavFile)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val lengths = blocks.associate { it.index to it.text.length }
        return parseAndValidate(raw, validated, lengths, expectedGeneration)
    }

    /**
     * Validates a server-emitted `chapter.wav.timing.v1.json` sidecar during Save download and,
     * when `textUnits == "utf16_prepared"`, projects each block's spans back onto the original
     * authored UTF-16 coordinates (`utf16_original`) using [UkrainianTextSpanMapper].
     *
     * Any block whose spans fail projection or bounds validation is cleanly downgraded to
     * [TimingGranularity.BLOCK] while keeping valid sibling blocks and the verified audio intact.
     */
    fun parseAndProjectForSave(
        rawJson: String,
        validated: OfflineAudioCache.ValidatedChapter,
        blocks: List<ReaderBlock>,
        preparedBlockTexts: Map<Int, String>,
        expectedGeneration: String? = null,
    ): ValidatedChapterTiming? {
        val root = runCatching { BoundedJson(rawJson, maxValues = 200_000).read() }.getOrNull() ?: return null
        val textUnits = (root["textUnits"] as? String)?.takeIf { it.isNotBlank() }
            ?: TimingCapability.TEXT_UNITS_UTF16_ORIGINAL
        if (textUnits != TimingCapability.TEXT_UNITS_UTF16_ORIGINAL &&
            textUnits != TimingCapability.TEXT_UNITS_UTF16_PREPARED
        ) {
            return null
        }
        val origById = blocks.associate { it.index to it.text }
        val validationLengths = if (textUnits == TimingCapability.TEXT_UNITS_UTF16_PREPARED) {
            blocks.associate { it.index to (preparedBlockTexts[it.index]?.length ?: it.text.length) }
        } else {
            blocks.associate { it.index to it.text.length }
        }
        val parsed = parseAndValidate(rawJson, validated, validationLengths, expectedGeneration) ?: return null
        if (textUnits == TimingCapability.TEXT_UNITS_UTF16_ORIGINAL) {
            return parsed.copy(textUnits = TimingCapability.TEXT_UNITS_UTF16_ORIGINAL)
        }
        val projectedTracks = parsed.blocks.map { track ->
            if (track.granularity == TimingGranularity.BLOCK || track.spans.isEmpty()) {
                track.copy(granularity = TimingGranularity.BLOCK, spans = emptyList())
            } else {
                val orig = origById[track.blockId]
                val prep = preparedBlockTexts[track.blockId]
                val projected = if (orig != null && prep != null) {
                    UkrainianTextSpanMapper.projectPreparedSpansToOriginal(orig, prep, track.spans)
                } else {
                    null
                }
                if (projected != null && projected.isNotEmpty()) {
                    track.copy(spans = projected)
                } else {
                    track.copy(granularity = TimingGranularity.BLOCK, spans = emptyList())
                }
            }
        }
        return parsed.copy(
            blocks = projectedTracks,
            textUnits = TimingCapability.TEXT_UNITS_UTF16_ORIGINAL,
        )
    }

    fun parseAndValidate(
        rawJson: String,
        validated: OfflineAudioCache.ValidatedChapter,
        blockTextLengths: Map<Int, Int>,
        expectedGeneration: String? = null,
    ): ValidatedChapterTiming? {
        val root = runCatching { BoundedJson(rawJson, maxValues = 200_000).read() }.getOrNull() ?: return null
        val version = root.exactInt("version") ?: return null
        if (version != TimingCapability.CURRENT_VERSION) return null

        val generation = (root["generation"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        if (expectedGeneration != null && generation != expectedGeneration) return null

        val sampleRate = root.exactInt("sampleRate") ?: return null
        if (sampleRate != validated.sampleRate) return null

        val dataBytes = root.exactLong("dataBytes") ?: return null
        if (dataBytes != validated.totalSamples * 2L) return null

        val textUnits = (root["textUnits"] as? String)?.takeIf { it.isNotBlank() }
            ?: TimingCapability.TEXT_UNITS_UTF16_ORIGINAL

        val blockCount = root.exactInt("blockCount") ?: return null
        val rawBlocks = root["blocks"] as? List<*> ?: return null
        if (blockCount != validated.entries.size || rawBlocks.size != validated.entries.size) {
            return null
        }

        val tracks = ArrayList<BlockTimingTrack>(validated.entries.size)
        for (i in validated.entries.indices) {
            val expected = validated.entries[i]
            val item = rawBlocks[i] as? Map<*, *> ?: return null
            val blockId = item.exactInt("blockId") ?: return null
            val startFrame = item.exactLong("startFrame") ?: return null
            val speechFrames = item.exactLong("speechFrames") ?: return null
            val granularity = TimingGranularity.fromWire(item["granularity"] as? String) ?: return null

            if (blockId != expected.blockIndex ||
                startFrame != expected.startSample ||
                speechFrames != expected.speechSamples
            ) {
                return null
            }

            val rawSpans = item["spans"] as? List<*>
            val origLen = blockTextLengths[blockId]
            if (granularity == TimingGranularity.BLOCK || rawSpans.isNullOrEmpty() || origLen == null || origLen <= 0) {
                tracks.add(
                    BlockTimingTrack(
                        blockId = blockId,
                        granularity = TimingGranularity.BLOCK,
                        startFrame = startFrame,
                        speechFrames = speechFrames,
                        spans = emptyList(),
                    )
                )
                continue
            }

            val parsedSpans = ArrayList<TimedTextSpan>(rawSpans.size)
            var spansValid = true
            var prevEndFrame = 0L
            for (rawSpan in rawSpans) {
                val sp = rawSpan as? Map<*, *>
                if (sp == null) {
                    spansValid = false
                    break
                }
                val uStart = sp.exactInt("utf16Start")
                val uEnd = sp.exactInt("utf16End")
                val fStart = sp.exactLong("startFrame")
                val fEnd = sp.exactLong("endFrame")
                if (uStart == null || uEnd == null || fStart == null || fEnd == null) {
                    spansValid = false
                    break
                }
                if (uStart < 0 || uEnd <= uStart || uEnd > origLen) {
                    spansValid = false
                    break
                }
                if (fStart < prevEndFrame || fEnd <= fStart || fEnd > speechFrames) {
                    spansValid = false
                    break
                }
                prevEndFrame = fEnd
                parsedSpans.add(TimedTextSpan(uStart, uEnd, fStart, fEnd))
            }

            tracks.add(
                if (spansValid) {
                    BlockTimingTrack(blockId, granularity, startFrame, speechFrames, parsedSpans)
                } else {
                    BlockTimingTrack(blockId, TimingGranularity.BLOCK, startFrame, speechFrames, emptyList())
                }
            )
        }

        return ValidatedChapterTiming(
            version = version,
            generation = generation,
            sampleRate = sampleRate,
            dataBytes = dataBytes,
            blocks = tracks,
            textUnits = textUnits,
        )
    }

    fun serialize(sidecar: ValidatedChapterTiming): String = buildString {
        append('{')
        append("\"version\":").append(sidecar.version)
        append(",\"generation\":").append(quoteJson(sidecar.generation))
        append(",\"sampleRate\":").append(sidecar.sampleRate)
        append(",\"dataBytes\":").append(sidecar.dataBytes)
        append(",\"blockCount\":").append(sidecar.blocks.size)
        append(",\"textUnits\":").append(quoteJson(sidecar.textUnits))
        append(",\"blocks\":[")
        sidecar.blocks.forEachIndexed { bi, blk ->
            if (bi > 0) append(',')
            append('{')
            append("\"blockId\":").append(blk.blockId)
            append(",\"granularity\":").append(quoteJson(blk.granularity.wireName))
            append(",\"startFrame\":").append(blk.startFrame)
            append(",\"speechFrames\":").append(blk.speechFrames)
            append(",\"spans\":[")
            blk.spans.forEachIndexed { si, sp ->
                if (si > 0) append(',')
                append("{\"utf16Start\":").append(sp.utf16Start)
                append(",\"utf16End\":").append(sp.utf16End)
                append(",\"startFrame\":").append(sp.startFrame)
                append(",\"endFrame\":").append(sp.endFrame)
                append('}')
            }
            append("]}")
        }
        append("]}")
    }

    private fun Map<*, *>.exactInt(key: String): Int? =
        runCatching { (this[key] as? BigDecimal)?.intValueExact() }.getOrNull()

    private fun Map<*, *>.exactLong(key: String): Long? =
        runCatching { (this[key] as? BigDecimal)?.longValueExact() }.getOrNull()

    private fun quoteJson(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}

/**
 * Deterministic O(log N) highlight and cold offline seek resolver on decoded presentation frames.
 */
object PlaybackTimingResolver {

    fun resolveAtBlockElapsed(
        track: BlockTimingTrack?,
        blockId: Int,
        elapsedFrames: Long,
    ): ActiveHighlight {
        if (track == null || track.granularity == TimingGranularity.BLOCK || track.spans.isEmpty()) {
            return ActiveHighlight(blockId, null, null, TimingGranularity.BLOCK)
        }
        val frame = elapsedFrames.coerceAtLeast(0L)
        if (frame >= track.speechFrames) {
            return ActiveHighlight(blockId, null, null, track.granularity)
        }
        val spans = track.spans
        var lo = 0
        var hi = spans.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val sp = spans[mid]
            when {
                frame < sp.startFrame -> hi = mid - 1
                frame >= sp.endFrame -> lo = mid + 1
                else -> return ActiveHighlight(blockId, sp.utf16Start, sp.utf16End, track.granularity)
            }
        }
        // Frame lies in an inter-word silence gap: keep block active without jumping prematurely.
        return ActiveHighlight(blockId, null, null, track.granularity)
    }

    fun resolveAtChapterFrame(
        validated: OfflineAudioCache.ValidatedChapter,
        timing: ValidatedChapterTiming?,
        chapterFrame: Long,
    ): ActiveHighlight? {
        val entries = validated.entries
        if (entries.isEmpty()) return null
        val frame = chapterFrame.coerceIn(0L, (validated.totalSamples - 1L).coerceAtLeast(0L))
        var lo = 0
        var hi = entries.lastIndex
        var matchIdx = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (entries[mid].startSample <= frame) {
                matchIdx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val entry = entries[matchIdx]
        val elapsed = (frame - entry.startSample).coerceAtLeast(0L)
        val track = timing?.blocksById?.get(entry.blockIndex)
        return resolveAtBlockElapsed(track, entry.blockIndex, elapsed)
    }
}
