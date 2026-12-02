package com.holos.reader.epub

/**
 * Pure-JVM formatter for readability-impacting CSS & writing-mode fallback notices (#185, #200).
 *
 * Keeps notices concise, truthful, and localized (Ukrainian / English) so readers know when
 * a chapter uses unsupported vertical column layout, complex 2D CSS, or fell back from an
 * unreadable embedded font, without claiming support that does not exist.
 */
object ReaderTypographyNotice {

    data class Notice(
        val summary: String,
        val hasVerticalFallback: Boolean,
        val hasComplexCssFallback: Boolean,
        val hasFontFallback: Boolean,
    )

    private val COMPLEX_LAYOUT_PREFIXES = listOf(
        "display: grid",
        "display: inline-grid",
        "display: flex",
        "display: inline-flex",
        "position:",
        "float:",
        "columns:",
        "column-count:",
        "column-width:",
        "grid-template-",
        "flex-direction:",
    )

    fun build(
        writingMode: WritingModeHint,
        diagnostics: CssStyleDiagnostics,
        embeddedFontFallbackUsed: Boolean = false,
        respectPublisherStyles: Boolean = true,
        en: Boolean = false,
    ): Notice? {
        val hasVertical = writingMode != WritingModeHint.HORIZONTAL_TB || diagnostics.hasVerticalWritingMode
        val complexProps = if (respectPublisherStyles) {
            diagnostics.unsupportedProperties.filter { prop ->
                val low = prop.lowercase()
                COMPLEX_LAYOUT_PREFIXES.any { low.startsWith(it) }
            }
        } else {
            emptyList()
        }
        val hasComplexCss = complexProps.isNotEmpty()
        val hasFontFallback = embeddedFontFallbackUsed && respectPublisherStyles

        if (!hasVertical && !hasComplexCss && !hasFontFallback) return null

        val parts = ArrayList<String>(3)
        if (hasVertical) {
            val modeLabel = if (writingMode == WritingModeHint.VERTICAL_LR) "vertical-lr" else "vertical-rl"
            parts.add(
                if (en) {
                    "Vertical writing ($modeLabel) shown in horizontal reflow"
                } else {
                    "Вертикальне письмо ($modeLabel) показано в горизонтальному режимі"
                },
            )
        }
        if (hasComplexCss) {
            val sample = complexProps.take(2).joinToString(", ")
            parts.add(
                if (en) {
                    "Simplified layout CSS ($sample)"
                } else {
                    "Спрощено складну верстку CSS ($sample)"
                },
            )
        }
        if (hasFontFallback) {
            parts.add(
                if (en) {
                    "Embedded font unavailable; using reader font"
                } else {
                    "Вбудований шрифт недоступний; використано шрифт читалки"
                },
            )
        }

        return Notice(
            summary = parts.joinToString(" · "),
            hasVerticalFallback = hasVertical,
            hasComplexCssFallback = hasComplexCss,
            hasFontFallback = hasFontFallback,
        )
    }
}
