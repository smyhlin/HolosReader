package com.holos.reader.epub

/**
 * Bounded, publication-local EPUB CSS parser and cascade evaluator (#185, #200).
 *
 * Keeps author typography strictly local to the current chapter/publication and evaluates only
 * a safe, reflow-preserving subset:
 * - text-align (left/right/center/justify/start/end)
 * - text-indent, margin-left/right, padding-left/right, margin-inline-start/end (em/rem/px/pt/%)
 * - line-height (unitless, em, %)
 * - white-space (normal, pre, pre-wrap, pre-line)
 * - writing-mode (horizontal-tb, vertical-rl, vertical-lr)
 * - direction (ltr, rtl)
 * - hyphens (none/auto/manual)
 * - font-style, font-weight, font-family (monospace detection), text-decoration
 *
 * Unsupported layout-breaking properties (position, float, display: grid/flex, columns,
 * transform, vertical writing modes) are recorded in [CssStyleDiagnostics] so callers can
 * surface accurate partial/unsupported behavior without breaking reflow or UTF-16 offsets.
 */
class EpubCssStylesheet(
    private val rules: List<CssRule>,
    val diagnostics: CssStyleDiagnostics,
) {
    data class SimpleSelector(
        val tag: String? = null,
        val className: String? = null,
        val id: String? = null,
    ) {
        val specificity: Int
            get() = (if (id != null) 100 else 0) +
                (if (className != null) 10 else 0) +
                (if (tag != null) 1 else 0)

        fun matches(el: ElementCssHint): Boolean {
            if (tag != null && tag != el.tag) return false
            if (id != null && id != el.id) return false
            if (className != null && className !in el.classes) return false
            return true
        }
    }

    data class CssSelector(
        val tag: String? = null,
        val className: String? = null,
        val id: String? = null,
        val ancestorTag: String? = null,
        val ancestorClass: String? = null,
        val ancestorChain: List<SimpleSelector> = emptyList(),
    ) {
        val specificity: Int
            get() {
                val base = (if (id != null) 100 else 0) +
                    (if (className != null) 10 else 0) +
                    (if (tag != null) 1 else 0)
                if (ancestorChain.isNotEmpty()) {
                    return base + ancestorChain.sumOf { it.specificity }
                }
                return base + (if (ancestorClass != null) 10 else 0) + (if (ancestorTag != null) 1 else 0)
            }
    }

    data class CssRule(
        val selector: CssSelector,
        val declarations: Map<String, String>,
        val order: Int,
    )

    data class ElementCssHint(
        val tag: String,
        val id: String? = null,
        val classes: Set<String> = emptySet(),
    )

    data class ResolvedStyle(
        val typography: BlockTypographyStyle = BlockTypographyStyle(),
        val dir: TextDirectionHint? = null,
        val inlineUnderline: Boolean = false,
        val inlineStrike: Boolean = false,
    )

    fun resolveForElement(
        element: ElementCssHint,
        ancestors: List<ElementCssHint> = emptyList(),
        inlineStyleAttr: String? = null,
        inherited: BlockTypographyStyle = BlockTypographyStyle(),
    ): ResolvedStyle {
        val matched = ArrayList<CssRule>(4)
        for (rule in rules) {
            if (matches(rule.selector, element, ancestors)) {
                matched.add(rule)
            }
        }
        matched.sortWith(compareBy<CssRule> { it.selector.specificity }.thenBy { it.order })

        val merged = LinkedHashMap<String, String>(8)
        for (r in matched) {
            merged.putAll(r.declarations)
        }
        if (!inlineStyleAttr.isNullOrBlank()) {
            merged.putAll(parseDeclarations(inlineStyleAttr))
        }

        var textAlign = inherited.textAlign
        var textIndentEm: Float? = null
        var marginStartEm: Float? = null
        var marginEndEm: Float? = null
        var lineHeightMult = inherited.lineHeightMult
        var fontSizeEm = inherited.fontSizeEm
        var whiteSpace = if (element.tag == "pre") WhiteSpaceHint.PRE else inherited.whiteSpace
        var writingMode = inherited.writingMode
        var hyphensNone = inherited.hyphensNone
        var isMonospace = if (element.tag == "pre") true else inherited.isMonospace
        var isItalic = inherited.isItalic
        var isBold = inherited.isBold
        var dir: TextDirectionHint? = null
        var inlineUnderline = false
        var inlineStrike = false

        for ((rawProp, rawVal) in merged) {
            val prop = rawProp.lowercase()
            val value = rawVal.replace("!important", "", ignoreCase = true).trim()
            val lower = value.lowercase()
            when (prop) {
                "text-align" -> when (lower) {
                    "left", "start" -> textAlign = TextAlignmentHint.START
                    "right", "end" -> textAlign = TextAlignmentHint.END
                    "center" -> textAlign = TextAlignmentHint.CENTER
                    "justify" -> textAlign = TextAlignmentHint.JUSTIFY
                }
                "text-indent" -> parseLengthToEm(lower)?.let {
                    textIndentEm = it.coerceIn(-4f, 12f)
                }
                "margin-left", "padding-left", "margin-inline-start", "padding-inline-start" -> {
                    parseLengthToEm(lower)?.let {
                        marginStartEm = ((marginStartEm ?: 0f) + it.coerceAtLeast(0f)).coerceIn(0f, 12f)
                    }
                }
                "margin-right", "padding-right", "margin-inline-end", "padding-inline-end" -> {
                    parseLengthToEm(lower)?.let {
                        marginEndEm = ((marginEndEm ?: 0f) + it.coerceAtLeast(0f)).coerceIn(0f, 12f)
                    }
                }
                "margin", "padding" -> {
                    val parts = lower.split(RE_WS).filter { it.isNotEmpty() }
                    if (parts.size == 2 || parts.size == 3) {
                        parseLengthToEm(parts[1])?.let {
                            if (it > 0f) {
                                marginStartEm = ((marginStartEm ?: 0f) + it).coerceIn(0f, 12f)
                                marginEndEm = ((marginEndEm ?: 0f) + it).coerceIn(0f, 12f)
                            }
                        }
                    } else if (parts.size >= 4) {
                        parseLengthToEm(parts[3])?.let {
                            if (it > 0f) marginStartEm = ((marginStartEm ?: 0f) + it).coerceIn(0f, 12f)
                        }
                        parseLengthToEm(parts[1])?.let {
                            if (it > 0f) marginEndEm = ((marginEndEm ?: 0f) + it).coerceIn(0f, 12f)
                        }
                    }
                }
                "line-height" -> parseLineHeight(lower)?.let {
                    lineHeightMult = it.coerceIn(1.0f, 2.6f)
                }
                "font-size" -> parseRelativeFontSizeEm(lower, inherited.fontSizeEm ?: 1f)?.let {
                    fontSizeEm = it.coerceIn(0.8f, 1.4f)
                }
                "white-space" -> when (lower) {
                    "pre" -> whiteSpace = WhiteSpaceHint.PRE
                    "pre-wrap", "break-spaces" -> whiteSpace = WhiteSpaceHint.PRE_WRAP
                    "pre-line" -> whiteSpace = WhiteSpaceHint.PRE_LINE
                    "normal", "nowrap" -> whiteSpace = WhiteSpaceHint.NORMAL
                }
                "writing-mode", "-epub-writing-mode", "-webkit-writing-mode" -> when (lower) {
                    "vertical-rl", "tb-rl" -> writingMode = WritingModeHint.VERTICAL_RL
                    "vertical-lr", "tb-lr" -> writingMode = WritingModeHint.VERTICAL_LR
                    "horizontal-tb", "lr-tb" -> writingMode = WritingModeHint.HORIZONTAL_TB
                }
                "direction" -> when (lower) {
                    "rtl" -> dir = TextDirectionHint.RTL
                    "ltr" -> dir = TextDirectionHint.LTR
                }
                "hyphens", "-webkit-hyphens", "-epub-hyphens", "adobe-hyphenate" -> {
                    hyphensNone = lower == "none"
                }
                "font-style" -> {
                    isItalic = lower == "italic" || lower == "oblique"
                }
                "font-weight" -> {
                    val num = lower.toIntOrNull()
                    isBold = lower == "bold" || lower == "bolder" || (num != null && num >= 600)
                }
                "font-family" -> {
                    if (lower.contains("monospace") || lower.contains("courier") || lower.contains("consolas")) {
                        isMonospace = true
                    }
                }
                "text-decoration", "text-decoration-line" -> {
                    if (lower.contains("underline")) inlineUnderline = true
                    if (lower.contains("line-through")) inlineStrike = true
                }
            }
        }

        return ResolvedStyle(
            typography = BlockTypographyStyle(
                textAlign = textAlign,
                textIndentEm = textIndentEm,
                marginStartEm = marginStartEm,
                marginEndEm = marginEndEm,
                lineHeightMult = lineHeightMult,
                fontSizeEm = fontSizeEm,
                whiteSpace = whiteSpace,
                writingMode = writingMode,
                hyphensNone = hyphensNone,
                isMonospace = isMonospace,
                isItalic = isItalic,
                isBold = isBold,
            ),
            dir = dir,
            inlineUnderline = inlineUnderline,
            inlineStrike = inlineStrike,
        )
    }

    private fun matches(
        sel: CssSelector,
        el: ElementCssHint,
        ancestors: List<ElementCssHint>,
    ): Boolean {
        if (sel.tag != null && sel.tag != el.tag) return false
        if (sel.id != null && sel.id != el.id) return false
        if (sel.className != null && sel.className !in el.classes) return false
        if (sel.ancestorChain.isNotEmpty()) {
            var ancIdx = 0
            for (req in sel.ancestorChain) {
                var matched = false
                while (ancIdx < ancestors.size) {
                    if (req.matches(ancestors[ancIdx++])) {
                        matched = true
                        break
                    }
                }
                if (!matched) return false
            }
            return true
        }
        if (sel.ancestorTag != null || sel.ancestorClass != null) {
            val ancMatch = ancestors.any { anc ->
                (sel.ancestorTag == null || anc.tag == sel.ancestorTag) &&
                    (sel.ancestorClass == null || sel.ancestorClass in anc.classes)
            }
            if (!ancMatch) return false
        }
        return true
    }

    companion object {
        val EMPTY = EpubCssStylesheet(emptyList(), CssStyleDiagnostics())

        private val RE_CSS_COMMENT = Regex("/\\*.*?\\*/", setOf(RegexOption.DOT_MATCHES_ALL))
        private val RE_WS = Regex("\\s+")
        private val UNSUPPORTED_PROPS = setOf(
            "position",
            "float",
            "columns",
            "column-count",
            "column-width",
            "transform",
            "grid-template-columns",
            "grid-template-rows",
            "flex-direction",
        )

        fun parse(cssSources: List<String>, hasFontObfuscation: Boolean = false): EpubCssStylesheet {
            if (cssSources.isEmpty() && !hasFontObfuscation) return EMPTY
            val rules = ArrayList<CssRule>(16)
            val unsupported = LinkedHashSet<String>()
            var hasVerticalWritingMode = false
            var order = 0

            for (rawCss in cssSources) {
                if (rawCss.isBlank()) continue
                val clean = RE_CSS_COMMENT.replace(rawCss, " ")
                var i = 0
                val len = clean.length
                while (i < len) {
                    while (i < len && clean[i].isWhitespace()) i++
                    if (i >= len) break
                    if (clean[i] == '@') {
                        val semi = clean.indexOf(';', i)
                        val brace = clean.indexOf('{', i)
                        if (semi >= 0 && (brace < 0 || semi < brace)) {
                            i = semi + 1
                            continue
                        }
                        if (brace < 0) break
                        val atHeader = clean.substring(i, brace).trim().lowercase()
                        val endBrace = findMatchingBrace(clean, brace)
                        if (atHeader.startsWith("@font-face")) {
                            unsupported.add("@font-face")
                        }
                        i = if (endBrace >= 0) endBrace + 1 else len
                        continue
                    }

                    val brace = clean.indexOf('{', i)
                    if (brace < 0) break
                    val closeBrace = findMatchingBrace(clean, brace)
                    if (closeBrace < 0) break

                    val selectorChunk = clean.substring(i, brace).trim()
                    val declChunk = clean.substring(brace + 1, closeBrace).trim()
                    i = closeBrace + 1

                    val decls = parseDeclarations(declChunk)
                    if (decls.isEmpty()) continue

                    for ((prop, value) in decls) {
                        val p = prop.lowercase()
                        val v = value.replace("!important", "", ignoreCase = true).trim().lowercase()
                        if (p in UNSUPPORTED_PROPS) {
                            unsupported.add("$p: $v")
                        } else if (p == "display" && (v == "grid" || v == "flex" || v == "inline-grid" || v == "inline-flex")) {
                            unsupported.add("display: $v")
                        } else if ((p == "writing-mode" || p == "-epub-writing-mode" || p == "-webkit-writing-mode") &&
                            (v == "vertical-rl" || v == "vertical-lr" || v == "tb-rl" || v == "tb-lr")
                        ) {
                            hasVerticalWritingMode = true
                            unsupported.add("writing-mode: $v")
                        }
                    }

                    for (singleSel in selectorChunk.split(',')) {
                        val parsedSel = parseSingleSelector(singleSel.trim()) ?: continue
                        rules.add(CssRule(parsedSel, decls, order++))
                    }
                }
            }

            return EpubCssStylesheet(
                rules = rules,
                diagnostics = CssStyleDiagnostics(
                    parsedRulesCount = rules.size,
                    unsupportedProperties = unsupported.toList(),
                    hasVerticalWritingMode = hasVerticalWritingMode,
                    hasFontObfuscation = hasFontObfuscation,
                ),
            )
        }

        fun scanInlineUnsupported(
            inlineStyleAttr: String?,
            unsupportedOut: MutableSet<String>,
        ): Boolean {
            if (inlineStyleAttr.isNullOrBlank()) return false
            var hasVertical = false
            for ((prop, value) in parseDeclarations(inlineStyleAttr)) {
                val p = prop.lowercase()
                val v = value.replace("!important", "", ignoreCase = true).trim().lowercase()
                if (p in UNSUPPORTED_PROPS) {
                    unsupportedOut.add("$p: $v")
                } else if (p == "display" && (v == "grid" || v == "flex" || v == "inline-grid" || v == "inline-flex")) {
                    unsupportedOut.add("display: $v")
                } else if ((p == "writing-mode" || p == "-epub-writing-mode" || p == "-webkit-writing-mode") &&
                    (v == "vertical-rl" || v == "vertical-lr" || v == "tb-rl" || v == "tb-lr")
                ) {
                    hasVertical = true
                    unsupportedOut.add("writing-mode: $v")
                }
            }
            return hasVertical
        }

        fun parseDeclarations(chunk: String): Map<String, String> {
            val out = LinkedHashMap<String, String>(6)
            for (part in chunk.split(';')) {
                val colon = part.indexOf(':')
                if (colon <= 0) continue
                val key = part.substring(0, colon).trim().lowercase()
                val value = part.substring(colon + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    out[key] = value
                }
            }
            return out
        }

        private fun parseSingleSelector(raw: String): CssSelector? {
            if (raw.isEmpty() || raw.contains(':') || raw.contains('[')) return null
            val parts = raw.replace('>', ' ').split(RE_WS).filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.size > 3) return null
            val target = parseSimpleToken(parts.last()) ?: return null
            if (parts.size == 1) return target
            val chain = ArrayList<SimpleSelector>(parts.size - 1)
            for (k in 0 until parts.size - 1) {
                val anc = parseSimpleToken(parts[k]) ?: return null
                chain.add(SimpleSelector(tag = anc.tag, className = anc.className, id = anc.id))
            }
            val firstAnc = chain.last()
            return target.copy(
                ancestorTag = firstAnc.tag,
                ancestorClass = firstAnc.className,
                ancestorChain = chain,
            )
        }

        private fun parseSimpleToken(token: String): CssSelector? {
            if (token.isEmpty() || token == "*") return null
            var tag: String? = null
            var className: String? = null
            var id: String? = null
            when {
                token.startsWith("#") -> id = token.substring(1).takeIf { it.isNotEmpty() }
                token.startsWith(".") -> className = token.substring(1).lowercase().takeIf { it.isNotEmpty() }
                token.contains('.') -> {
                    val dot = token.indexOf('.')
                    tag = token.substring(0, dot).lowercase().takeIf { it.isNotEmpty() }
                    className = token.substring(dot + 1).lowercase().takeIf { it.isNotEmpty() }
                }
                token.contains('#') -> {
                    val hash = token.indexOf('#')
                    tag = token.substring(0, hash).lowercase().takeIf { it.isNotEmpty() }
                    id = token.substring(hash + 1).takeIf { it.isNotEmpty() }
                }
                else -> tag = token.lowercase()
            }
            if (tag == null && className == null && id == null) return null
            return CssSelector(tag = tag, className = className, id = id)
        }

        private fun findMatchingBrace(text: String, openIdx: Int): Int {
            var depth = 0
            for (k in openIdx until text.length) {
                when (text[k]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return k
                    }
                }
            }
            return -1
        }

        internal fun parseLengthToEm(raw: String): Float? {
            val s = raw.trim().lowercase()
            if (s == "0") return 0f
            return when {
                s.endsWith("rem") -> s.removeSuffix("rem").trim().toFloatOrNull()
                s.endsWith("em") -> s.removeSuffix("em").trim().toFloatOrNull()
                s.endsWith("px") -> s.removeSuffix("px").trim().toFloatOrNull()?.div(16f)
                s.endsWith("pt") -> s.removeSuffix("pt").trim().toFloatOrNull()?.div(12f)
                s.endsWith("%") -> s.removeSuffix("%").trim().toFloatOrNull()?.div(25f)
                else -> s.toFloatOrNull()
            }
        }

        internal fun parseLineHeight(raw: String): Float? {
            val s = raw.trim().lowercase()
            if (s == "normal") return null
            return when {
                s.endsWith("%") -> s.removeSuffix("%").trim().toFloatOrNull()?.div(100f)
                s.endsWith("em") -> s.removeSuffix("em").trim().toFloatOrNull()
                s.endsWith("rem") -> s.removeSuffix("rem").trim().toFloatOrNull()
                else -> s.toFloatOrNull()
            }
        }

        internal fun parseRelativeFontSizeEm(raw: String, parentEm: Float): Float? {
            val s = raw.trim().lowercase()
            return when {
                s == "smaller" || s == "small" -> parentEm * 0.88f
                s == "x-small" -> parentEm * 0.82f
                s == "larger" || s == "large" -> parentEm * 1.15f
                s == "x-large" -> parentEm * 1.3f
                s == "medium" -> 1.0f
                s.endsWith("rem") -> s.removeSuffix("rem").trim().toFloatOrNull()
                s.endsWith("em") -> s.removeSuffix("em").trim().toFloatOrNull()?.times(parentEm)
                s.endsWith("%") -> s.removeSuffix("%").trim().toFloatOrNull()?.div(100f)?.times(parentEm)
                else -> null
            }
        }
    }
}
