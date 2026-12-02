package com.holos.reader.epub

/**
 * Pure-JVM accessibility semantics for EPUB block rendering and the illustration viewer (#209, #189).
 *
 * Kept free of Android framework dependencies so every rule (heading reset on recycled rows,
 * publisher alt-text action descriptions, decorative empty-alt handling, duplicate footnote/caption
 * speech avoidance, and image viewer focus return-point math) is deterministically unit-tested.
 */
object ReaderAccessibilitySemantics {

    data class ImageSemantics(
        val isDecorative: Boolean,
        val contentDescription: String?,
        val clickable: Boolean,
    )

    data class TableRowAccessibilityInfo(
        val rowIndex: Int,
        val rowCount: Int,
        val columnCount: Int,
        val isHeader: Boolean,
        val maxRowSpan: Int = 1,
        val maxColSpan: Int = 1,
        val hasImageInRow: Boolean = false,
    )

    data class TextBlockSemantics(
        val isHeading: Boolean,
        val contentDescription: String?,
        val stateDescription: String?,
        val isDecorative: Boolean,
        val headingLevel: Int? = null,
        val tableRowInfo: TableRowAccessibilityInfo? = null,
    )

    data class AccessibilityField(
        val label: String,
        val value: String,
        val declared: Boolean,
    )

    data class PublicationAccessibilityReport(
        val hasDeclaration: Boolean,
        val statusTitle: String,
        val statusDetail: String,
        val fields: List<AccessibilityField>,
    )

    /** Heading semantics apply strictly to HEADING_1..HEADING_3; all other recycled rows reset to false. */
    fun isHeading(type: BlockType): Boolean = headingLevel(type) != null

    /** Returns 1..3 for EPUB heading levels or null for non-heading recycled rows. */
    fun headingLevel(type: BlockType): Int? = when (type) {
        BlockType.HEADING_1 -> 1
        BlockType.HEADING_2 -> 2
        BlockType.HEADING_3 -> 3
        else -> null
    }

    /**
     * Computes accessibility semantics for an EPUB image block.
     *
     * - Decorative images (`alt=""`, `role="presentation"|"none"`, `aria-hidden="true"`) are hidden
     *   from TalkBack and non-clickable so recycled views never leak stale descriptions or click actions.
     * - Informative images pass publisher `alt` text into the action `contentDescription`, unless an
     *   immediately following [BlockType.CAPTION] has identical text (avoiding duplicate consecutive speech).
     */
    fun imageSemantics(
        block: ReaderBlock,
        nextBlock: ReaderBlock? = null,
        en: Boolean = false,
        preview: Boolean = false,
    ): ImageSemantics {
        if (block.type != BlockType.IMAGE || block.isDecorativeImage) {
            return ImageSemantics(isDecorative = true, contentDescription = null, clickable = false)
        }
        val alt = block.text.trim()
        val nextCaption = if (nextBlock?.type == BlockType.CAPTION) nextBlock.text.trim() else ""
        val duplicatesCaption = alt.isNotEmpty() && nextCaption.isNotEmpty() && alt.equals(nextCaption, ignoreCase = true)
        val openAction = if (en) "Open illustration" else "Відкрити ілюстрацію"
        val description = when {
            alt.isNotEmpty() && !duplicatesCaption ->
                if (preview) alt else "$alt. $openAction"
            duplicatesCaption ->
                if (preview) null else openAction
            else -> {
                val fallback = if (en) "Illustration" else "Ілюстрація"
                if (preview) fallback else "$fallback. $openAction"
            }
        }
        return ImageSemantics(
            isDecorative = false,
            contentDescription = description,
            clickable = !preview && block.imageEntryPath != null,
        )
    }

    data class GalleryItem(
        val blockPosition: Int,
        val entryPath: String,
        val altText: String,
        val captionText: String,
        val imageMapAreas: List<ImageMapArea> = emptyList(),
    )

    /**
     * Extracts all non-decorative, addressable illustrations in chapter order for gallery navigation (#189).
     * Pairs each illustration with an immediately following [BlockType.CAPTION] if present.
     */
    fun extractGalleryItems(blocks: List<ReaderBlock>): List<GalleryItem> {
        val out = ArrayList<GalleryItem>()
        for (i in blocks.indices) {
            val b = blocks[i]
            val path = b.imageEntryPath
            if (b.type == BlockType.IMAGE && !b.isDecorativeImage && !path.isNullOrBlank()) {
                val next = blocks.getOrNull(i + 1)
                val caption = if (next?.type == BlockType.CAPTION) next.text.trim() else ""
                out.add(
                    GalleryItem(
                        blockPosition = i,
                        entryPath = path,
                        altText = b.text.trim(),
                        captionText = caption,
                        imageMapAreas = b.imageMapAreas,
                    )
                )
            }
        }
        return out
    }

    /** TalkBack-friendly notice when a referenced illustration asset is absent or unreadable (#189). */
    fun unavailableImageDescription(
        altText: String?,
        captionText: String? = null,
        en: Boolean = false,
    ): String {
        val prefix = if (en) "Illustration unavailable" else "Ілюстрація недоступна"
        val base = imageViewerContentDescription(altText = altText, en = en, captionText = captionText)
        val generic = if (en) "Illustration" else "Ілюстрація"
        return if (base.equals(generic, ignoreCase = true)) prefix else "$prefix. $base"
    }

    /** Human-readable and TalkBack-friendly gallery counter label (e.g. "Illustration 1 of 3"). */
    fun galleryPositionLabel(index: Int, total: Int, en: Boolean = false): String {
        val safeTotal = total.coerceAtLeast(1)
        val safePos = (index + 1).coerceIn(1, safeTotal)
        return if (en) "Illustration $safePos of $safeTotal" else "Ілюстрація $safePos із $safeTotal"
    }

    /** Content description for the zoomed illustration inside the image viewer dialog. */
    fun imageViewerContentDescription(
        altText: String?,
        en: Boolean = false,
        captionText: String? = null,
        galleryIndex: Int = -1,
        galleryTotal: Int = 0,
    ): String {
        val alt = altText?.trim().orEmpty()
        val cap = captionText?.trim().orEmpty()
        val body = when {
            alt.isNotEmpty() && cap.isNotEmpty() && !alt.equals(cap, ignoreCase = true) -> "$alt. $cap"
            alt.isNotEmpty() -> alt
            cap.isNotEmpty() -> cap
            else -> if (en) "Illustration" else "Ілюстрація"
        }
        return if (galleryTotal > 1 && galleryIndex in 0 until galleryTotal) {
            "${galleryPositionLabel(galleryIndex, galleryTotal, en)}. $body"
        } else {
            body
        }
    }

    /**
     * Computes accessibility semantics for a text/divider block row (safe for recycled views).
     *
     * - Footnotes keep `contentDescription = null` so TalkBack speaks `TextView.text` once without
     *   duplicating the note body, while exposing a concise `stateDescription` ("Footnote" / "Примітка").
     * - Horizontal rules (`BlockType.HR`) are marked decorative so visual `•  •  •` dots are not read aloud.
     */
    fun textBlockSemantics(block: ReaderBlock, en: Boolean = false): TextBlockSemantics {
        if (block.type == BlockType.HR) {
            return TextBlockSemantics(
                isHeading = false,
                contentDescription = null,
                stateDescription = null,
                isDecorative = true,
                headingLevel = null,
            )
        }
        val level = headingLevel(block.type)
        val tableInfo = if (block.type == BlockType.TABLE_ROW) {
            val rowIdx = block.tableRowIndex.coerceAtLeast(0)
            val rowCount = block.tableRowCount.coerceAtLeast(rowIdx + 1)
            val colCount = block.tableColumnCount.coerceAtLeast(block.tableCells.size.coerceAtLeast(1))
            val maxRowSpan = block.tableCells.maxOfOrNull { it.rowSpan } ?: 1
            val maxColSpan = block.tableCells.maxOfOrNull { it.colSpan } ?: 1
            val hasImg = block.tableCells.any { it.hasImage }
            TableRowAccessibilityInfo(
                rowIndex = rowIdx,
                rowCount = rowCount,
                columnCount = colCount,
                isHeader = block.isTableHeader || block.tableCells.any { it.isHeader },
                maxRowSpan = maxRowSpan,
                maxColSpan = maxColSpan,
                hasImageInRow = hasImg,
            )
        } else null
        val stateDesc = when {
            level != null -> if (en) "Level $level" else "Рівень $level"
            block.type == BlockType.FOOTNOTE -> if (en) "Footnote" else "Примітка"
            tableInfo != null -> {
                val rowPos = tableInfo.rowIndex + 1
                val base = when {
                    block.isTableHeader -> if (en) {
                        "Table header, row $rowPos of ${tableInfo.rowCount}"
                    } else {
                        "Заголовок таблиці, рядок $rowPos із ${tableInfo.rowCount}"
                    }
                    else -> if (en) {
                        "Table row $rowPos of ${tableInfo.rowCount}"
                    } else {
                        "Рядок таблиці $rowPos із ${tableInfo.rowCount}"
                    }
                }
                val spanParts = ArrayList<String>(2)
                if (tableInfo.maxColSpan > 1) {
                    spanParts.add(if (en) "spans ${tableInfo.maxColSpan} columns" else "об'єднує ${tableInfo.maxColSpan} стовпці")
                }
                if (tableInfo.maxRowSpan > 1) {
                    spanParts.add(if (en) "spans ${tableInfo.maxRowSpan} rows" else "об'єднує ${tableInfo.maxRowSpan} рядки")
                }
                if (spanParts.isEmpty()) base else "$base, ${spanParts.joinToString(", ")}"
            }
            else -> null
        }
        return TextBlockSemantics(
            isHeading = level != null,
            contentDescription = null,
            stateDescription = stateDesc,
            isDecorative = false,
            headingLevel = level,
            tableRowInfo = tableInfo,
        )
    }

    /** Clearly named label for toggling narration auto-follow (#209). */
    fun audioFollowActionLabel(following: Boolean, en: Boolean = false): String = when {
        following && en -> "Follow audio: on"
        following -> "Слідувати за озвученням: увімкнено"
        en -> "Follow audio: off"
        else -> "Слідувати за озвученням: вимкнено"
    }

    /**
     * Formats EPUB Accessibility 1.1 metadata for the Book Info dialog, strictly distinguishing
     * absent declarations from publisher-claimed features or hazards (#209).
     */
    fun formatPublicationAccessibility(
        meta: PublicationAccessibilityMetadata?,
        en: Boolean = false,
    ): PublicationAccessibilityReport {
        val m = meta ?: PublicationAccessibilityMetadata()
        val notDeclared = if (en) "Not declared by publisher" else "Не вказано видавцем"
        if (!m.hasAnyDeclaration) {
            return PublicationAccessibilityReport(
                hasDeclaration = false,
                statusTitle = if (en) {
                    "No accessibility metadata declared by publisher"
                } else {
                    "Видавець не вказав метадані доступності"
                },
                statusDetail = if (en) {
                    "This EPUB does not declare access modes, accessibility features, or hazards. Absence of metadata does not confirm whether features exist or hazards are absent."
                } else {
                    "Це видання не містить декларацій щодо режимів доступу, функцій доступності чи ризиків. Відсутність метаданих не підтверджує наявність функцій або відсутність ризиків."
                },
                fields = listOf(
                    AccessibilityField(if (en) "Access modes" else "Режими доступу", notDeclared, declared = false),
                    AccessibilityField(if (en) "Accessibility features" else "Функції доступності", notDeclared, declared = false),
                    AccessibilityField(if (en) "Accessibility hazards" else "Ризики доступності", notDeclared, declared = false),
                    AccessibilityField(if (en) "Accessibility summary" else "Опис доступності", notDeclared, declared = false),
                ),
            )
        }

        val fields = ArrayList<AccessibilityField>(7)
        fields.add(
            AccessibilityField(
                label = if (en) "Access modes" else "Режими доступу",
                value = m.accessModes.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ") { formatA11yToken(it, en) } ?: notDeclared,
                declared = m.accessModes.isNotEmpty(),
            ),
        )
        if (m.accessModeSufficient.isNotEmpty()) {
            fields.add(
                AccessibilityField(
                    label = if (en) "Sufficient access modes" else "Достатні режими доступу",
                    value = m.accessModeSufficient.joinToString("; ") { combo ->
                        combo.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            .joinToString(" + ") { formatA11yToken(it, en) }
                    },
                    declared = true,
                ),
            )
        }
        fields.add(
            AccessibilityField(
                label = if (en) "Accessibility features" else "Функції доступності",
                value = m.accessibilityFeatures.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ") { formatA11yToken(it, en) } ?: notDeclared,
                declared = m.accessibilityFeatures.isNotEmpty(),
            ),
        )
        fields.add(
            AccessibilityField(
                label = if (en) "Accessibility hazards" else "Ризики доступності",
                value = m.accessibilityHazards.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ") { formatA11yToken(it, en) } ?: notDeclared,
                declared = m.accessibilityHazards.isNotEmpty(),
            ),
        )
        fields.add(
            AccessibilityField(
                label = if (en) "Accessibility summary" else "Опис доступності",
                value = m.accessibilitySummary?.takeIf { it.isNotBlank() } ?: notDeclared,
                declared = !m.accessibilitySummary.isNullOrBlank(),
            ),
        )
        if (m.conformsTo.isNotEmpty()) {
            fields.add(
                AccessibilityField(
                    label = if (en) "Declared conformance" else "Заявлена відповідність",
                    value = m.conformsTo.joinToString("\n"),
                    declared = true,
                ),
            )
        }
        if (m.certifiedBy.isNotEmpty()) {
            fields.add(
                AccessibilityField(
                    label = if (en) "Certified by" else "Сертифіковано",
                    value = m.certifiedBy.joinToString(", "),
                    declared = true,
                ),
            )
        }

        return PublicationAccessibilityReport(
            hasDeclaration = true,
            statusTitle = if (en) {
                "Publisher-declared accessibility metadata"
            } else {
                "Метадані доступності (декларація видавця)"
            },
            statusDetail = if (en) {
                "Values below are declared by the publisher in the EPUB package and are not independently verified by HolosReader."
            } else {
                "Наведені нижче значення вказані видавцем у пакеті EPUB і не перевіряються HolosReader незалежно."
            },
            fields = fields,
        )
    }

    fun formatA11yToken(token: String, en: Boolean = false): String {
        val t = token.trim()
        return when (t.lowercase()) {
            "textual" -> if (en) "Textual" else "Текстовий"
            "visual" -> if (en) "Visual" else "Візуальний"
            "auditory" -> if (en) "Auditory" else "Аудіо"
            "tactile" -> if (en) "Tactile" else "Тактильний"
            "structuralnavigation" -> if (en) "Structural navigation" else "Структурна навігація"
            "alternativetext" -> if (en) "Alternative text" else "Альтернативний текст"
            "longdescription" -> if (en) "Long descriptions" else "Розширені описи"
            "tableofcontents" -> if (en) "Table of contents" else "Зміст"
            "printpagenumbers" -> if (en) "Print page numbers" else "Номери друкованих сторінок"
            "readingorder" -> if (en) "Reading order" else "Порядок читання"
            "displaytransformability" -> if (en) "Display transformability" else "Адаптивне відображення"
            "mathml" -> "MathML"
            "synchronizedaudiotext" -> if (en) "Synchronized audio/text" else "Синхронізоване аудіо та текст"
            "noflashinghazard" -> if (en) "No flashing hazard" else "Без мерехтіння"
            "nomotionsimulationhazard" -> if (en) "No motion simulation hazard" else "Без симуляції руху"
            "nosoundhazard" -> if (en) "No sound hazard" else "Без звукових ризиків"
            "flashing" -> if (en) "Flashing hazard" else "Ризик мерехтіння"
            "motionsimulation" -> if (en) "Motion simulation hazard" else "Ризик симуляції руху"
            "sound" -> if (en) "Sound hazard" else "Звуковий ризик"
            "none" -> if (en) "None declared (none)" else "Не заявлено (none)"
            "unknown" -> if (en) "Unknown" else "Невідомо"
            else -> t
        }
    }

    /**
     * Resolves the visible child index inside a ListView for restoring focus to [targetAdapterPosition]
     * after closing the image viewer, or `-1` if that row is currently off-screen.
     */
    fun resolveVisibleChildIndex(
        targetAdapterPosition: Int,
        firstVisiblePosition: Int,
        childCount: Int,
    ): Int {
        if (targetAdapterPosition < 0 || firstVisiblePosition < 0 || childCount <= 0) return -1
        val childIdx = targetAdapterPosition - firstVisiblePosition
        return if (childIdx in 0 until childCount) childIdx else -1
    }

    /**
     * Filters speakable blocks to avoid duplicate footnote/note speech in mixed chapters while
     * preserving dedicated notes-only chapters and deduplicating consecutive identical footnote blocks.
     */
    fun speakableBlocksWithoutDuplicateNotes(
        blocks: List<ReaderBlock>,
        includeFootnotesInQueue: Boolean = false,
    ): List<ReaderBlock> {
        val filtered = PublisherNoteExtractor.filterSpeakableBlocks(blocks, includeFootnotesInQueue)
        if (filtered.size <= 1) return filtered
        val out = ArrayList<ReaderBlock>(filtered.size)
        var prevFootnoteNorm: String? = null
        for (block in filtered) {
            if (block.type == BlockType.FOOTNOTE) {
                val norm = block.text.trim().lowercase()
                if (norm == prevFootnoteNorm) continue
                prevFootnoteNorm = norm
            } else {
                prevFootnoteNorm = null
            }
            out.add(block)
        }
        return out
    }
}
