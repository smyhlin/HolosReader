package com.holos.reader.remote

import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.g2p.UkrainianTextNormalizer

internal const val READER_PREPARED_TEXT_MODE = "reader-prepared-v1"
internal const val READER_PREPARATION_REVISION = "uk-reader-stress-v3"

internal fun requirePreparedText(voice: ReaderVoice) {
    if (!voice.acceptsPreparedText) throw ReaderApiException(ReaderApiProblem.PREPARED_UNAVAILABLE)
}

/** Prepare orthographic Ukrainian text. The server still owns model-specific stress and synthesis. */
internal fun readerNarrationSegments(raw: String, maxPoints: Int, stressify: (String) -> String): List<String> =
    readerNarrationSegments(raw, maxPoints, Int.MAX_VALUE, stressify)

internal fun readerNarrationSegments(
    raw: String,
    maxPoints: Int,
    maxUtf8Bytes: Int,
    stressify: (String) -> String,
): List<String> {
    require(maxPoints > 0 && maxUtf8Bytes > 0)
    val text = try {
        val normalized = UkrainianTextNormalizer.normalize(raw, ensureTerminalPunctuation = true)
        if (normalized.isBlank()) return emptyList()
        stressify(normalized).trim()
    } catch (_: Exception) {
        throw ReaderApiException(ReaderApiProblem.PREPARATION_FAILED)
    }
    if (text.isBlank() || text.codePoints().anyMatch(Character::isDigit)) {
        throw ReaderApiException(ReaderApiProblem.PREPARATION_FAILED)
    }
    fun utf8Bytes(value: String) = value.encodeToByteArray().size
    if (text.codePointCount(0, text.length) <= maxPoints && utf8Bytes(text) <= maxUtf8Bytes) return listOf(text)
    // Never split a word or detach an explicit stress mark at a transport limit.
    // Old servers can advertise a very small code-point bound; refuse an unsplittable
    // lexical token instead of emitting malformed or differently pronounced fragments.
    val whitespace = Regex("[\\s\\p{Z}]+")
    val sourceTokens = text.split(whitespace)
    fun points(value: String) = value.codePointCount(0, value.length)
    if (sourceTokens.any { points(it) > maxPoints || utf8Bytes(it) > maxUtf8Bytes }) {
        throw ReaderApiException(ReaderApiProblem.PREPARATION_FAILED)
    }
    // SentenceSplitter's soft bound is measured in UTF-16 code units. Do not let it
    // cut a fitting astral token before the second, actual code-point/UTF-8 check below.
    val utf16Bound = maxOf(maxPoints, sourceTokens.maxOf(String::length))
    val phrases = SentenceSplitter.split(text, maxChars = utf16Bound)
    return buildList {
        for (phrase in phrases) {
            val current = StringBuilder()
            var used = 0
            var usedBytes = 0
            for (word in phrase.split(whitespace).filter(String::isNotEmpty)) {
                val size = points(word)
                val bytes = utf8Bytes(word)
                if (used != 0 && (used + 1 + size > maxPoints || usedBytes + 1 + bytes > maxUtf8Bytes)) {
                    add(current.toString())
                    current.clear()
                    used = 0
                    usedBytes = 0
                }
                if (used != 0) {
                    current.append(' ')
                    used += 1
                    usedBytes += 1
                }
                current.append(word)
                used += size
                usedBytes += bytes
            }
            if (used != 0) add(current.toString())
        }
    }
}
