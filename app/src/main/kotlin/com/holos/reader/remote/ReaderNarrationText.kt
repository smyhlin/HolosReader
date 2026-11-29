package com.holos.reader.remote

import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.g2p.UkrainianTextNormalizer

internal const val READER_PREPARED_TEXT_MODE = "reader-prepared-v1"
internal const val READER_PREPARATION_REVISION = "uk-reader-stress-v1"

internal fun requirePreparedText(voice: ReaderVoice) {
    if (!voice.acceptsPreparedText) throw ReaderApiException(ReaderApiProblem.PREPARED_UNAVAILABLE)
}

/** Prepare orthographic Ukrainian text. The server still owns model-specific stress and synthesis. */
internal fun readerNarrationSegments(raw: String, maxPoints: Int, stressify: (String) -> String): List<String> {
    require(maxPoints > 0)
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
    if (text.codePointCount(0, text.length) <= maxPoints) return listOf(text)
    val phrases = SentenceSplitter.split(text, maxChars = maxPoints)
    // The sentence splitter uses a minimum UTF-16 limit. Enforce smaller advertised limits in code points.
    return buildList {
        for (phrase in phrases) {
            var start = 0
            var pointsLeft = phrase.codePointCount(0, phrase.length)
            while (pointsLeft > 0) {
                val size = minOf(pointsLeft, maxPoints)
                val end = phrase.offsetByCodePoints(start, size)
                phrase.substring(start, end).trim().takeIf(String::isNotEmpty)?.let(::add)
                start = end
                pointsLeft -= size
            }
        }
    }
}
