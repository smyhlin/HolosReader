package com.holos.reader.remote

import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UkrainianTextNormalizer
import com.holos.reader.g2p.UserStressOverrides

// Reader API v1's Holos voice honors explicit word stress. Its Supertonic voice uses Ukrainian text.
internal val ReaderVoice.acceptsStressOverrides: Boolean get() = voice == "holos-uk"

/** Prepare orthographic Ukrainian text. The server still owns model-specific stress and synthesis. */
internal fun readerNarrationSegments(raw: String, maxPoints: Int, overrides: UserStressOverrides?): List<String> {
    require(maxPoints > 0)
    val normalized = UkrainianTextNormalizer.normalize(raw, ensureTerminalPunctuation = true)
    if (normalized.isBlank()) return emptyList()
    val text = overrides?.let { UkrainianStressifier.applyOverridesOnly(normalized, it) } ?: normalized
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
