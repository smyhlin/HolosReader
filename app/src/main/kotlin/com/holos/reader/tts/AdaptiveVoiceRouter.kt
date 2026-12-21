package com.holos.reader.tts

import com.holos.reader.epub.InlineLanguageSpan

enum class VoiceRole(
    val labelUk: String,
    val shortLabelUk: String,
    val previewTextUk: String,
    val labelEn: String,
    val shortLabelEn: String,
) {
    NARRATOR(
        labelUk = "Оповідач",
        shortLabelUk = "Оповідач",
        previewTextUk = "Привіт! Я читатиму для тебе цю книгу українською.",
        labelEn = "Narrator",
        shortLabelEn = "Narrator",
    ),
    SYSTEM(
        labelUk = "[СИСТЕМА]",
        shortLabelUk = "[Система]",
        previewTextUk = "Система активована. Навичка першого рівня успішно розблокована.",
        labelEn = "[SYSTEM]",
        shortLabelEn = "[System]",
    ),
    DIALOGUE(
        labelUk = "Діалоги (— / «»)",
        shortLabelUk = "— / «» Діалоги",
        previewTextUk = "Тримайся поруч, попереду на нас чекає справжнє випробування!",
        labelEn = "Dialogue (— / «»)",
        shortLabelEn = "— / «» Dialogue",
    );

    fun label(en: Boolean): String = if (en) labelEn else labelUk
    fun shortLabel(en: Boolean): String = if (en) shortLabelEn else shortLabelUk
}

data class VoiceSegment(
    val role: VoiceRole,
    val text: String,
)

data class VoiceSegmentWithSpans(
    val role: VoiceRole,
    val text: String,
    val sourceStart: Int,
    val sourceEnd: Int,
    val langSpans: List<InlineLanguageSpan> = emptyList(),
)

/**
 * Context-aware adaptive narration router for Ukrainian light novels & LitRPG:
 * - `[СИСТЕМА]`, `[...]`, `【...】`, `《...》`, `『...』` and LitRPG status/skill lines → [VoiceRole.SYSTEM]
 * - Direct speech starting with long dash (`—` / `–`), with smart splitting of Ukrainian author
 *   attribution clauses (`— Репліка! — сказав він. — Продовження.`) → [VoiceRole.DIALOGUE] / [VoiceRole.NARRATOR]
 * - Quoted direct speech (`«...»`, `“...”`, `„...”`, `"..."`) used in translated web novels without
 *   leading dashes, while keeping inline quoted titles/terms (`книжку «Шляхи крові»`) in [VoiceRole.NARRATOR]
 * - Standard prose → [VoiceRole.NARRATOR]
 */
object AdaptiveVoiceRouter {

    private val RE_INLINE_SYSTEM = Regex(
        """(\[[^\]]{2,}\]|【[^】]{2,}】|《[^》]{2,}》|『[^』]{2,}』)"""
    )

    private val RE_SYSTEM_KEYWORD_LINE = Regex(
        """^(?:Ранг(?:\s+родоводу)?|Статура|Сила|Спритність|Дух|Інтелект|Мудрість|Витривалість|Здоров['’]я|Мана|Опір|Захист|Атака|Навичка|Вміння|Здібність|Титул|Клас|Рівень|Досвід|Перезаряджання|Ефект|Опис|Стан|Статус|Квест|Завдання|Нагорода|Повідомлення|Система|Увага|HP|MP|XP|SP)\b(?:\s*(?:[:★☆+«]|\d|[IVXІ]{1,4}\b))""",
        RegexOption.IGNORE_CASE
    )

    private val RE_LEADING_DASH = Regex("""^[«"„]?\s*[—–]\s*""")

    // Split dialogue vs author attribution only after sentence/clause punctuation before ` — `
    private val RE_DIALOGUE_SPLIT = Regex("""(?<=[,.!?…»"])\s+[—–]\s+""")

    // Match outer quoted spans; guillemets `«...»` come first so nested `„...“` inside `«...»` stay intact.
    private val RE_QUOTED_SPAN = Regex(
        """«([^»]+)»|“([^”]+)”|„([^“”"]+)["“”]|"([^"]+)""""
    )

    private val RE_LEADING_ATTRIBUTION_DASH = Regex("""^\s*[—–]\s*""")

    /**
     * Segments [raw] into adaptive voice roles while preserving monotonic source offsets and
     * remapping any overlapping [InlineLanguageSpan]s into each segment's local coordinates
     * (safe with repeated words).
     */
    fun segmentParagraphWithSpans(
        raw: String,
        langSpans: List<InlineLanguageSpan>,
    ): List<VoiceSegmentWithSpans> {
        val segments = segmentParagraph(raw)
        if (segments.isEmpty()) return emptyList()
        val out = ArrayList<VoiceSegmentWithSpans>(segments.size)
        var cursor = 0
        for (seg in segments) {
            val segText = seg.text
            var segStart = raw.indexOf(segText, cursor)
            var segEnd = if (segStart >= 0) segStart + segText.length else -1
            if (segStart < 0) {
                // Fallback when punctuation/quotes were normalized: bound using monotonic first/last token.
                val tokens = segText.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val firstTok = tokens.firstOrNull()
                val lastTok = tokens.lastOrNull()
                val firstPos = if (firstTok != null) raw.indexOf(firstTok, cursor) else -1
                if (firstPos >= 0) {
                    segStart = firstPos
                    val lastPos = if (lastTok != null) raw.indexOf(lastTok, firstPos) else -1
                    segEnd = if (lastPos >= 0 && lastTok != null) (lastPos + lastTok.length).coerceAtMost(raw.length)
                        else (firstPos + segText.length).coerceAtMost(raw.length)
                } else {
                    segStart = cursor.coerceAtMost(raw.length)
                    segEnd = (segStart + segText.length).coerceAtMost(raw.length)
                }
            }
            val remapped = if (langSpans.isEmpty()) {
                emptyList()
            } else {
                val localSpans = ArrayList<InlineLanguageSpan>()
                var spanLocalCursor = 0
                for (sp in langSpans) {
                    val ovStart = maxOf(sp.start, segStart)
                    val ovEnd = minOf(sp.end, segEnd)
                    if (ovEnd <= ovStart) continue
                    val directStart = ovStart - segStart
                    val directEnd = ovEnd - segStart
                    if (
                        directStart >= 0 &&
                        directEnd <= segText.length &&
                        segText.substring(directStart, directEnd) == raw.substring(ovStart, ovEnd)
                    ) {
                        localSpans.add(InlineLanguageSpan(directStart, directEnd, sp.lang, sp.dir))
                        spanLocalCursor = maxOf(spanLocalCursor, directEnd)
                    } else {
                        val needle = raw.substring(ovStart, ovEnd)
                        val localPos = segText.indexOf(needle, spanLocalCursor)
                        if (localPos >= 0) {
                            localSpans.add(InlineLanguageSpan(localPos, localPos + needle.length, sp.lang, sp.dir))
                            spanLocalCursor = localPos + needle.length
                        }
                    }
                }
                localSpans
            }
            out.add(VoiceSegmentWithSpans(seg.role, segText, segStart, segEnd, remapped))
            cursor = maxOf(cursor, segEnd)
        }
        return out
    }

    fun segmentParagraph(raw: String): List<VoiceSegment> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()

        // 1. Whole-block system message or LitRPG status sheet line
        if (isWholeBlockSystem(text)) {
            return listOf(VoiceSegment(VoiceRole.SYSTEM, text))
        }

        // 2. Peel any leading bracketed system tags so leading-dash / leading-quote dialogue
        // immediately after `[Tag]` is still recognized on the remaining text (R828/R829).
        val out = ArrayList<VoiceSegment>()
        var rest = text
        while (rest.isNotEmpty()) {
            val m = RE_INLINE_SYSTEM.matchAt(rest, 0)
            if (m != null && hasLetters(m.value)) {
                val sysText = m.value.trim()
                if (sysText.isNotEmpty()) out.add(VoiceSegment(VoiceRole.SYSTEM, sysText))
                rest = rest.substring(m.range.last + 1).trimStart()
            } else {
                break
            }
        }

        // 3. Determine dialogue vs narrator boundaries on the intact remainder, then split any
        // inline system tags inside each segment while preserving its dialogue/narrator role (R829).
        if (rest.isNotEmpty()) {
            val baseSegments = segmentProseOrDialogue(rest)
            for (seg in baseSegments) {
                if (seg.role == VoiceRole.SYSTEM) {
                    out.add(seg)
                } else {
                    out.addAll(splitInlineSystemInSegment(seg))
                }
            }
        }
        return mergeAdjacent(out)
    }

    private fun splitInlineSystemInSegment(seg: VoiceSegment): List<VoiceSegment> {
        val sysMatches = RE_INLINE_SYSTEM.findAll(seg.text).filter { hasLetters(it.value) }.toList()
        if (sysMatches.isEmpty()) return listOf(seg)
        val out = ArrayList<VoiceSegment>(sysMatches.size * 2 + 1)
        var cursor = 0
        for (m in sysMatches) {
            if (m.range.first > cursor) {
                val before = seg.text.substring(cursor, m.range.first).trim()
                if (before.isNotEmpty()) out.add(VoiceSegment(seg.role, before))
            }
            val sysText = m.value.trim()
            if (sysText.isNotEmpty()) out.add(VoiceSegment(VoiceRole.SYSTEM, sysText))
            cursor = m.range.last + 1
        }
        if (cursor < seg.text.length) {
            val tail = seg.text.substring(cursor).trim()
            if (tail.isNotEmpty()) out.add(VoiceSegment(seg.role, tail))
        }
        return out
    }

    fun resolveVoice(
        role: VoiceRole,
        prefs: ReaderPreferences,
        availableVoices: List<String>,
    ): String? = resolveVoice(
        role = role,
        selectedVoice = prefs.selectedVoice,
        adaptiveVoicesEnabled = prefs.adaptiveVoicesEnabled,
        systemVoice = prefs.systemVoice,
        dialogueVoice = prefs.dialogueVoice,
        availableVoices = availableVoices,
    )

    fun resolveVoice(
        role: VoiceRole,
        selectedVoice: String?,
        adaptiveVoicesEnabled: Boolean,
        systemVoice: String?,
        dialogueVoice: String?,
        availableVoices: List<String>,
    ): String? {
        fun valid(v: String?): String? = v?.takeIf {
            it.startsWith(CustomVoiceLoader.CUSTOM_PREFIX) || it in availableVoices
        }

        val narrator = valid(selectedVoice)
            ?: "Speaker_84".takeIf { it in availableVoices }
            ?: availableVoices.firstOrNull()
        if (!adaptiveVoicesEnabled || role == VoiceRole.NARRATOR) return narrator

        return when (role) {
            VoiceRole.NARRATOR -> narrator
            VoiceRole.SYSTEM -> valid(systemVoice) ?: pickContrastingDefault(
                narrator = narrator,
                availableVoices = availableVoices,
                preferredIfNarratorMale = listOf("Speaker_78", "Speaker_30", "Speaker_12", "Speaker_26"),
                preferredIfNarratorFemale = listOf("Speaker_78", "Speaker_36", "Speaker_11", "Speaker_0"),
            )
            VoiceRole.DIALOGUE -> valid(dialogueVoice) ?: pickContrastingDefault(
                narrator = narrator,
                availableVoices = availableVoices,
                preferredIfNarratorMale = listOf("Speaker_3", "Speaker_43", "Speaker_21", "Speaker_67"),
                preferredIfNarratorFemale = listOf("Speaker_3", "Speaker_0", "Speaker_84", "Speaker_53"),
            )
        }
    }

    private fun pickContrastingDefault(
        narrator: String?,
        availableVoices: List<String>,
        preferredIfNarratorMale: List<String>,
        preferredIfNarratorFemale: List<String>,
    ): String? {
        val narratorGender = narrator?.let { HolosVoiceCatalog.info(it).gender }
        val candidates = if (narratorGender == VoiceGender.FEMALE) {
            preferredIfNarratorFemale
        } else {
            preferredIfNarratorMale
        }
        return candidates.firstOrNull { it in availableVoices && it != narrator }
            ?: availableVoices.firstOrNull { it != narrator }
            ?: narrator
    }

    private val RE_SYSTEM_PREFIX_TAG = Regex(
        """^\s*(?:\[(?:СИСТЕМА|УВАГА|ПОВІДОМЛЕННЯ|СТАТУС|НАВИЧКА|КВЕСТ|ОТРИМАНО|РІВЕНЬ|ЕВОЛЮЦІЯ|СИСТЕМНЕ[^\]]*)\]|【(?:СИСТЕМА|УВАГА|ПОВІДОМЛЕННЯ|СТАТУС)[^】]*】)""",
        RegexOption.IGNORE_CASE
    )

    private fun isSingleWrappedSpan(text: String, open: Char, close: Char): Boolean =
        text.length >= 2 && text.first() == open && text.last() == close && text.indexOf(close, 1) == text.lastIndex

    private fun isWholeBlockSystem(text: String): Boolean {
        val wrappedSystem = isSingleWrappedSpan(text, '[', ']') ||
            isSingleWrappedSpan(text, '【', '】') ||
            isSingleWrappedSpan(text, '《', '》') ||
            isSingleWrappedSpan(text, '『', '』')
        if (wrappedSystem && hasLetters(text)) return true
        if (RE_SYSTEM_PREFIX_TAG.containsMatchIn(text)) return true
        if (text.contains('★') || text.contains('☆')) return true
        if (RE_SYSTEM_KEYWORD_LINE.containsMatchIn(text)) return true
        return false
    }

    private fun segmentProseOrDialogue(text: String): List<VoiceSegment> {
        if (RE_LEADING_DASH.containsMatchIn(text)) {
            return segmentDashDialogue(text)
        }
        return segmentQuotedDialogue(text)
    }

    private fun segmentDashDialogue(text: String): List<VoiceSegment> {
        val cleaned = text.replaceFirst(RE_LEADING_DASH, "").trim()
        if (cleaned.isEmpty()) return emptyList()

        val parts = RE_DIALOGUE_SPLIT.split(cleaned).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size <= 1) {
            return listOf(VoiceSegment(VoiceRole.DIALOGUE, cleaned))
        }

        // Ukrainian dialogue alternates: Dialogue -> Author attribution -> Dialogue -> ...
        val segments = ArrayList<VoiceSegment>(parts.size)
        var inDialogue = true
        for ((idx, part) in parts.withIndex()) {
            if (idx == 0) {
                segments.add(VoiceSegment(VoiceRole.DIALOGUE, part))
                continue
            }
            val firstLetter = part.firstOrNull { it.isLetter() }
            if (inDialogue && firstLetter != null && firstLetter.isLowerCase()) {
                // Lowercase after ` — ` indicates author's remark ("сказав він.")
                inDialogue = false
                segments.add(VoiceSegment(VoiceRole.NARRATOR, part))
            } else if (!inDialogue) {
                // Subsequent ` — ` after author remark returns to direct speech
                inDialogue = true
                segments.add(VoiceSegment(VoiceRole.DIALOGUE, part))
            } else {
                segments.add(VoiceSegment(VoiceRole.DIALOGUE, part))
            }
        }
        return segments
    }

    /**
     * Recognizes direct speech enclosed in quotation marks (`«...»`, `“...”`, `„...”`, `"..."`)
     * without a leading em-dash, while preserving inline quoted titles/terms (`книжку «Шляхи крові»`,
     * `слово «вкрали»`, `Корпорації «Небо»`) as [VoiceRole.NARRATOR].
     */
    private fun segmentQuotedDialogue(text: String): List<VoiceSegment> {
        val matches = RE_QUOTED_SPAN.findAll(text).toList()
        if (matches.isEmpty()) {
            return listOf(VoiceSegment(VoiceRole.NARRATOR, text))
        }

        val dialogueMatches = matches.filter { m -> isDialogueQuote(text, m) }
        if (dialogueMatches.isEmpty()) {
            return listOf(VoiceSegment(VoiceRole.NARRATOR, text))
        }

        val out = ArrayList<VoiceSegment>(dialogueMatches.size * 2 + 1)
        var cursor = 0
        for (m in dialogueMatches) {
            if (m.range.first > cursor) {
                val before = text.substring(cursor, m.range.first)
                    .let { if (cursor > 0) it.replaceFirst(RE_LEADING_ATTRIBUTION_DASH, "") else it }
                    .trim()
                if (hasSpeakableContent(before)) {
                    out.add(VoiceSegment(VoiceRole.NARRATOR, before))
                }
            }

            // Include optional trailing sentence punctuation placed outside the closing quote (`«...».`)
            var endIdx = m.range.last + 1
            var trailingPunct = ""
            if (endIdx < text.length && text[endIdx] in charArrayOf('.', '!', '?', '…')) {
                trailingPunct = text[endIdx].toString()
                endIdx++
            }

            val inner = (m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: m.value).trim()
            val innerLast = inner.lastOrNull()
            val spoken = if (trailingPunct.isNotEmpty() && (innerLast == null || innerLast !in charArrayOf('.', '!', '?', '…'))) {
                inner + trailingPunct
            } else {
                inner
            }
            if (hasSpeakableContent(spoken)) {
                out.add(VoiceSegment(VoiceRole.DIALOGUE, spoken))
            }
            cursor = endIdx
        }

        if (cursor < text.length) {
            val tail = text.substring(cursor)
                .replaceFirst(RE_LEADING_ATTRIBUTION_DASH, "")
                .trim()
            if (hasSpeakableContent(tail)) {
                out.add(VoiceSegment(VoiceRole.NARRATOR, tail))
            }
        }

        return if (out.isEmpty()) listOf(VoiceSegment(VoiceRole.NARRATOR, text)) else out
    }

    private fun isDialogueQuote(fullText: String, m: MatchResult): Boolean {
        val inner = (m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: "").trim()
        if (!hasLetters(inner)) return false

        val before = fullText.substring(0, m.range.first).trimEnd()
        val after = fullText.substring(m.range.last + 1).trimStart()

        // 1. Quote at the very start of the paragraph (`«Репліка».` or `«Репліка!» — сказав він.`)
        if (before.isEmpty()) {
            val onlyTrailingPunct = after.all { it in ".!?…," }
            val followedByAttributionDash = after.startsWith("—") || after.startsWith("–") ||
                (after.length >= 2 && after[0] in ",.!?" && after.substring(1).trimStart().let { it.startsWith("—") || it.startsWith("–") })
            if (onlyTrailingPunct || followedByAttributionDash) return true
        }

        // 2. Quote introduced by colon (`закричав: «Обережно!»`, `продовжив: «Я знаю…»`)
        if (before.endsWith(":")) return true

        // 3. Quote immediately following a finished sentence (e.g. merged paragraphs `...крові.«Невже це кінець?»`)
        if (before.isNotEmpty() && before.last() in charArrayOf('.', '!', '?', '…')) {
            val firstLetter = inner.firstOrNull { it.isLetter() }
            val hasSpeechEnding = (inner.lastOrNull()?.let { it in charArrayOf('!', '?', '…', '.') } == true) || after.startsWith(".")
            if (hasSpeechEnding && (firstLetter == null || firstLetter.isUpperCase())) {
                return true
            }
        }

        // 4. Quote followed by Ukrainian author attribution dash (`«Репліка?» — запитав він.`)
        if (after.startsWith("—") || after.startsWith("–")) return true

        return false
    }

    private fun mergeAdjacent(items: List<VoiceSegment>): List<VoiceSegment> {
        val out = ArrayList<VoiceSegment>(items.size)
        for (item in items) {
            if (!hasSpeakableContent(item.text)) continue
            val last = out.lastOrNull()
            if (last != null && last.role == item.role) {
                out[out.lastIndex] = VoiceSegment(last.role, "${last.text} ${item.text}")
            } else {
                out.add(item)
            }
        }
        return out
    }

    private fun hasLetters(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (Character.isLetter(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun hasSpeakableContent(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }
}
