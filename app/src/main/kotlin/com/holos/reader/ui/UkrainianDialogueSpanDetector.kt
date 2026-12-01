package com.holos.reader.ui

/**
 * Pure visual spoken-span detector for Ukrainian direct speech.
 *
 * Strictly read-only with respect to source text: returns half-open UTF-16 character
 * ranges `[start, end)` within the unmodified input string without altering text,
 * narration segmentation, or TTS voice routing.
 *
 * Confident spoken spans:
 * - Ukrainian em-dash / en-dash dialogue (`— ...`, `– ...`), splitting out lowercase
 *   narrator attributions (`— Репліка, — сказав він, — продовження.`) so only spoken
 *   spans are styled and narrator attributions remain plain.
 * - Quoted Ukrainian dialogue (`«...»`, `“...”`, `„...”`, `"..."`) when clearly direct
 *   speech (standalone spoken paragraph, colon-introduced speech, followed by an
 *   attribution dash, resumed after an attribution dash, or following a completed
 *   sentence with speech punctuation).
 *
 * Plain by default:
 * - Inline quoted titles, terms, names, and scare quotes (`книжку «Шляхи крові»`).
 * - Italic non-dialogue (internal thoughts, epigraphs, letters) unless explicitly
 *   opted in AND confident.
 * - System/status blocks (`[СИСТЕМА]`, LitRPG stat lines) and ambiguous punctuation.
 */
data class DialogueSpokenSpan(
    val start: Int,
    val end: Int,
) {
    init {
        require(start >= 0 && end > start) { "Invalid DialogueSpokenSpan [$start, $end)" }
    }
}

object UkrainianDialogueSpanDetector {

    private val RE_SYSTEM_PREFIX_TAG = Regex(
        """^\s*(?:\[(?:СИСТЕМА|УВАГА|ПОВІДОМЛЕННЯ|СТАТУС|НАВИЧКА|КВЕСТ|ОТРИМАНО|РІВЕНЬ|ЕВОЛЮЦІЯ|СИСТЕМНЕ[^\]]*)\]|【(?:СИСТЕМА|УВАГА|ПОВІДОМЛЕННЯ|СТАТУС)[^】]*】)""",
        RegexOption.IGNORE_CASE,
    )

    private val RE_SYSTEM_KEYWORD_LINE = Regex(
        """^\s*(?:Ранг(?:\s+родоводу)?|Статура|Сила|Спритність|Дух|Інтелект|Мудрість|Витривалість|Здоров['’]я|Мана|Опір|Захист|Атака|Навичка|Вміння|Здібність|Титул|Клас|Рівень|Досвід|Перезаряджання|Ефект|Опис|Стан|Статус|Квест|Завдання|Нагорода|Повідомлення|Система|Увага|HP|MP|XP|SP)\b(?:\s*(?:[:★☆+«]|\d|[IVXІ]{1,4}\b))""",
        RegexOption.IGNORE_CASE,
    )

    // Paragraph starts with optional whitespace (and optional opening quote before dash), then a single em/en dash.
    private val RE_LEADING_DASH = Regex("""^\s*(?:[«"„]\s*)?([—–])(?![—–-])""")

    // Boundary between dialogue and narrator attribution: clause/sentence punctuation + spaces + em/en dash + spaces.
    private val RE_DASH_SPLIT_BOUNDARY = Regex("""(?<=[,.!?…»"”])\s+[—–]\s+""")

    // Quoted spans: guillemets first so nested inner quotes stay intact.
    private val RE_QUOTED_SPAN = Regex(
        """«([^»]+)»|“([^”]+)”|„([^“”"]+)["“”]|"([^"]+)""""
    )

    private val RE_WORD = Regex("""[\p{L}\p{N}]+""")

    fun detectSpokenSpans(
        text: String,
        italicRanges: List<IntRange> = emptyList(),
        treatItalicAsDialogue: Boolean = false,
    ): List<DialogueSpokenSpan> {
        if (text.isBlank()) return emptyList()
        val trimmed = text.trim()
        if (isSystemBlock(trimmed)) return emptyList()

        val leadingDash = RE_LEADING_DASH.find(text)
        if (leadingDash != null) {
            return detectDashDialogueSpans(text, leadingDash.range.first)
        }

        val quoted = detectQuotedDialogueSpans(text)
        if (quoted.isNotEmpty()) return quoted

        // Italic non-dialogue stays plain by default (`treatItalicAsDialogue` is always false unless explicitly enabled).
        if (treatItalicAsDialogue && italicRanges.isNotEmpty()) {
            val out = ArrayList<DialogueSpokenSpan>()
            for (r in italicRanges) {
                val s = r.first.coerceIn(0, text.length)
                val e = (r.last + 1).coerceIn(s, text.length)
                if (e > s && hasLetters(text.substring(s, e))) {
                    out.add(DialogueSpokenSpan(s, e))
                }
            }
            return normalizeSpans(out, text.length)
        }

        return emptyList()
    }

    private fun detectDashDialogueSpans(text: String, firstNonSpaceStart: Int): List<DialogueSpokenSpan> {
        // Skip leading whitespace for the first span start
        var startIdx = firstNonSpaceStart
        while (startIdx < text.length && text[startIdx].isWhitespace()) startIdx++
        if (startIdx >= text.length) return emptyList()

        val boundaries = RE_DASH_SPLIT_BOUNDARY.findAll(text).filter { it.range.first > startIdx }.toList()
        if (boundaries.isEmpty()) {
            val endIdx = trimEndIndex(text, text.length)
            if (endIdx <= startIdx) return emptyList()
            val body = text.substring(startIdx, endIdx)
            if (!hasLetters(body)) return emptyList()
            return listOf(DialogueSpokenSpan(startIdx, endIdx))
        }

        data class RawPiece(
            val dashStart: Int,
            val contentStart: Int,
            val contentEnd: Int,
        )

        val pieces = ArrayList<RawPiece>(boundaries.size + 1)
        // Piece 0: from startIdx to first boundary start
        pieces.add(RawPiece(startIdx, startIdx, trimEndIndex(text, boundaries[0].range.first)))

        for (i in boundaries.indices) {
            val b = boundaries[i]
            val dashIdx = text.indexOfAny(charArrayOf('—', '–'), startIndex = b.range.first).coerceAtLeast(b.range.first)
            val contentStart = b.range.last + 1
            val rawEnd = if (i + 1 < boundaries.size) boundaries[i + 1].range.first else text.length
            val contentEnd = trimEndIndex(text, rawEnd)
            pieces.add(RawPiece(dashIdx, contentStart, contentEnd))
        }

        if (pieces.isEmpty()) return emptyList()
        val firstSlice = text.substring(pieces[0].contentStart, pieces[0].contentEnd.coerceAtLeast(pieces[0].contentStart))
        if (!hasLetters(firstSlice)) return emptyList()

        val out = ArrayList<DialogueSpokenSpan>(pieces.size)
        var inDialogue = true

        for ((idx, piece) in pieces.withIndex()) {
            if (piece.contentEnd <= piece.contentStart) continue
            val slice = text.substring(piece.contentStart, piece.contentEnd)
            if (!hasLetters(slice)) continue

            if (idx == 0) {
                out.add(DialogueSpokenSpan(piece.contentStart, piece.contentEnd))
                continue
            }

            val firstLetter = slice.firstOrNull { it.isLetter() }
            if (inDialogue && firstLetter != null && firstLetter.isLowerCase()) {
                // Lowercase after ` — ` indicates Ukrainian narrator attribution ("сказав він.") -> keep plain.
                inDialogue = false
            } else if (!inDialogue) {
                // Subsequent ` — ` after narrator attribution resumes spoken direct speech.
                inDialogue = true
                out.add(DialogueSpokenSpan(piece.dashStart, piece.contentEnd))
            } else {
                // Another uppercase spoken clause after ` — `
                out.add(DialogueSpokenSpan(piece.dashStart, piece.contentEnd))
            }
        }

        return normalizeSpans(out, text.length)
    }

    private fun detectQuotedDialogueSpans(text: String): List<DialogueSpokenSpan> {
        val matches = RE_QUOTED_SPAN.findAll(text).toList()
        if (matches.isEmpty()) return emptyList()

        val out = ArrayList<DialogueSpokenSpan>(matches.size)
        var hadPriorDialogueQuote = false

        for (m in matches) {
            if (!isConfidentDialogueQuote(text, m, hadPriorDialogueQuote)) continue
            var endIdx = m.range.last + 1
            // Include optional sentence-final punctuation immediately following the closing quote (`«...».`)
            if (endIdx < text.length && text[endIdx] in charArrayOf('.', '!', '?', '…')) {
                endIdx++
            }
            out.add(DialogueSpokenSpan(m.range.first, endIdx))
            hadPriorDialogueQuote = true
        }

        return normalizeSpans(out, text.length)
    }

    private fun isConfidentDialogueQuote(
        fullText: String,
        m: MatchResult,
        hadPriorDialogueQuote: Boolean,
    ): Boolean {
        val inner = (m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: "").trim()
        if (!hasLetters(inner)) return false

        val before = fullText.substring(0, m.range.first).trimEnd()
        val after = fullText.substring(m.range.last + 1).trimStart()
        val wordCount = RE_WORD.findAll(inner).count()
        val firstLetter = inner.firstOrNull { it.isLetter() }
        val startsWithUpper = firstLetter?.isUpperCase() == true
        val hasSpeechEnding = (inner.lastOrNull()?.let { it in charArrayOf('!', '?', '…', '.') } == true) ||
            after.startsWith(".") || after.startsWith("!") || after.startsWith("?") || after.startsWith("…")

        // 1. Standalone quoted paragraph (`«Привіт, як справи?»` or `«Стій!»`)
        if (before.isEmpty() && after.all { it in ".!?…" }) {
            if (wordCount >= 2 || hasSpeechEnding) return true
        }

        // 2. Followed by Ukrainian narrator attribution dash (`«Привіт!» — сказав він.`, `«Я знаю,» — прошепотіла вона`)
        if (isFollowedByAttributionDash(after)) {
            return true
        }

        // 3. Introduced by colon (`Він сказав: «Привіт!»`, `Вона прошепотіла: «Не бійся».`)
        if (before.endsWith(":")) {
            if (startsWithUpper || hasSpeechEnding || wordCount >= 2) return true
        }

        // 4. Continuation quote after narrator attribution within the same paragraph (`«Привіт,» — сказав він, — «як справи?»`)
        if (hadPriorDialogueQuote && (before.endsWith("—") || before.endsWith("–"))) {
            return true
        }

        // 5. Quote immediately following a completed sentence with uppercase start + speech punctuation
        if (before.isNotEmpty() && before.last() in charArrayOf('.', '!', '?', '…')) {
            if (startsWithUpper && hasSpeechEnding) return true
        }

        return false
    }

    private fun isFollowedByAttributionDash(afterTrimmedStart: String): Boolean {
        if (afterTrimmedStart.isEmpty()) return false
        var rest = afterTrimmedStart
        // Skip optional punctuation outside closing quote (e.g., `«Привіт», — сказав він.`)
        if (rest.isNotEmpty() && rest[0] in charArrayOf(',', '.', '!', '?', '…')) {
            rest = rest.substring(1).trimStart()
        }
        if (rest.isEmpty() || (rest[0] != '—' && rest[0] != '–')) return false
        val afterDash = rest.substring(1).trimStart()
        val firstLetter = afterDash.firstOrNull { it.isLetter() } ?: return false
        return firstLetter.isLowerCase()
    }

    private fun isSystemBlock(trimmed: String): Boolean {
        val wrappedSystem = (trimmed.startsWith("[") && trimmed.endsWith("]")) ||
            (trimmed.startsWith("【") && trimmed.endsWith("】")) ||
            (trimmed.startsWith("《") && trimmed.endsWith("》")) ||
            (trimmed.startsWith("『") && trimmed.endsWith("』"))
        if (wrappedSystem && hasLetters(trimmed)) return true
        if (RE_SYSTEM_PREFIX_TAG.containsMatchIn(trimmed)) return true
        if (trimmed.contains('★') || trimmed.contains('☆')) return true
        if (RE_SYSTEM_KEYWORD_LINE.containsMatchIn(trimmed)) return true
        return false
    }

    private fun trimEndIndex(text: String, endExclusive: Int): Int {
        var idx = endExclusive.coerceAtMost(text.length)
        while (idx > 0 && text[idx - 1].isWhitespace()) idx--
        return idx
    }

    private fun hasLetters(s: String): Boolean = s.any { it.isLetter() }

    private fun normalizeSpans(spans: List<DialogueSpokenSpan>, textLength: Int): List<DialogueSpokenSpan> {
        if (spans.isEmpty()) return emptyList()
        val sorted = spans
            .mapNotNull { sp ->
                val s = sp.start.coerceIn(0, textLength)
                val e = sp.end.coerceIn(s, textLength)
                if (e > s) DialogueSpokenSpan(s, e) else null
            }
            .sortedWith(compareBy<DialogueSpokenSpan> { it.start }.thenBy { it.end })
        val merged = ArrayList<DialogueSpokenSpan>(sorted.size)
        for (sp in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && sp.start <= prev.end) {
                merged[merged.lastIndex] = DialogueSpokenSpan(prev.start, maxOf(prev.end, sp.end))
            } else {
                merged.add(sp)
            }
        }
        return merged
    }
}
