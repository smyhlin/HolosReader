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

    sealed class TableGridSlot {
        data class Cell(val cell: TableCellMetadata) : TableGridSlot()
        data class RowSpanSpacer(val colIndex: Int, val colSpan: Int) : TableGridSlot()
    }

    /**
     * Converts a [BlockType.TABLE_ROW]'s sparse [TableCellMetadata] list into an ordered list of
     * visual grid slots, inserting [TableGridSlot.RowSpanSpacer] placeholders for columns occupied
     * by a preceding row's `rowspan > 1` so subsequent rows stay vertically aligned in the 2D grid.
     */
    fun buildTableGridSlots(block: ReaderBlock): List<TableGridSlot> {
        if (block.type != BlockType.TABLE_ROW || block.tableCells.isEmpty()) return emptyList()
        val sorted = block.tableCells.sortedBy { it.colIndex }
        val totalCols = block.tableColumnCount.coerceAtLeast(
            sorted.maxOfOrNull { it.colIndex + it.colSpan.coerceAtLeast(1) } ?: 0,
        )
        val out = ArrayList<TableGridSlot>(sorted.size + 2)
        var cursor = 0
        for (cell in sorted) {
            val col = cell.colIndex.coerceAtLeast(cursor)
            if (col > cursor) {
                out.add(TableGridSlot.RowSpanSpacer(colIndex = cursor, colSpan = col - cursor))
            }
            val span = cell.colSpan.coerceAtLeast(1)
            out.add(TableGridSlot.Cell(cell))
            cursor = col + span
        }
        if (cursor < totalCols) {
            out.add(TableGridSlot.RowSpanSpacer(colIndex = cursor, colSpan = totalCols - cursor))
        }
        return out
    }

    /**
     * Computes consistent per-column widths (in dp) across all contiguous rows of the table
     * containing [tableRowPosition], scaling with [fontSizeSp] and [fontScale] so wide tables
     * and 200% font scale scroll horizontally in 2D without clipping cell text or illustrations.
     */
    fun computeTableColumnWidthsDp(
        blocks: List<ReaderBlock>,
        tableRowPosition: Int,
        fontSizeSp: Float,
        fontScale: Float = 1f,
    ): IntArray {
        val anchor = blocks.getOrNull(tableRowPosition) ?: return IntArray(0)
        if (anchor.type != BlockType.TABLE_ROW) return IntArray(0)

        var start = tableRowPosition
        while (start > 0) {
            val prev = blocks[start - 1]
            if (prev.type == BlockType.TABLE_ROW) {
                if (blocks[start].tableRowIndex == 0 && prev.tableRowIndex >= 0) break
                start--
            } else if (prev.type == BlockType.IMAGE && start >= 2 && blocks[start - 2].type == BlockType.TABLE_ROW) {
                start--
            } else {
                break
            }
        }
        var end = tableRowPosition
        while (end < blocks.lastIndex) {
            val next = blocks[end + 1]
            if (next.type == BlockType.TABLE_ROW) {
                if (next.tableRowIndex == 0) break
                end++
            } else if (next.type == BlockType.IMAGE && end + 2 < blocks.size && blocks[end + 2].type == BlockType.TABLE_ROW && blocks[end + 2].tableRowIndex != 0) {
                end++
            } else {
                break
            }
        }

        val rows = (start..end).mapNotNull { idx -> blocks[idx].takeIf { it.type == BlockType.TABLE_ROW } }
        val colCount = rows.maxOfOrNull { row ->
            maxOf(row.tableColumnCount, row.tableCells.maxOfOrNull { it.colIndex + it.colSpan.coerceAtLeast(1) } ?: 0)
        }?.coerceAtLeast(1) ?: 1

        val scale = ((fontSizeSp / 16f) * fontScale.coerceIn(0.85f, 2.5f)).coerceIn(0.85f, 3.0f)
        val minColDp = (84f * scale).toInt().coerceIn(76, 180)
        val maxColDp = (220f * scale).toInt().coerceIn(180, 320)
        val imgMinColDp = (108f * scale).toInt().coerceIn(96, 200)
        val widths = IntArray(colCount) { minColDp }

        for (row in rows) {
            for (cell in row.tableCells) {
                val span = cell.colSpan.coerceAtLeast(1)
                val colStart = cell.colIndex.coerceIn(0, colCount - 1)
                val longestLine = cell.text.split('\n').maxOfOrNull { it.length } ?: 0
                val textNeedDp = ((longestLine * 7.8f + 24f) * scale).toInt()
                val cellNeedDp = maxOf(
                    if (cell.hasImage) imgMinColDp else minColDp,
                    textNeedDp,
                ).coerceAtMost(maxColDp * span)
                val perColNeed = (cellNeedDp + span - 1) / span
                for (c in colStart until (colStart + span).coerceAtMost(colCount)) {
                    if (perColNeed > widths[c]) {
                        widths[c] = perColNeed.coerceAtMost(maxColDp)
                    }
                }
            }
        }
        return widths
    }

    /** TalkBack-friendly description for an individual cell inside a 2D table grid. */
    fun tableCellContentDescription(
        cell: TableCellMetadata,
        rowCount: Int,
        columnCount: Int,
        en: Boolean = false,
    ): String {
        val parts = ArrayList<String>(4)
        val rowPos = cell.rowIndex + 1
        val colPos = cell.colIndex + 1
        if (cell.isHeader) {
            parts.add(if (en) "Header" else "Заголовок")
        }
        parts.add(
            if (en) "Row $rowPos of $rowCount, column $colPos of $columnCount"
            else "Рядок $rowPos із $rowCount, стовпець $colPos із $columnCount",
        )
        if (cell.colSpan > 1) {
            parts.add(if (en) "spans ${cell.colSpan} columns" else "об'єднує ${cell.colSpan} стовпці")
        }
        if (cell.rowSpan > 1) {
            parts.add(if (en) "spans ${cell.rowSpan} rows" else "об'єднує ${cell.rowSpan} рядки")
        }
        if (cell.text.isNotBlank()) {
            parts.add(cell.text.trim())
        }
        if (cell.hasImage && !cell.isDecorativeImage) {
            val alt = cell.imageAlt?.trim().orEmpty()
            parts.add(
                when {
                    alt.isNotEmpty() -> if (en) "Illustration: $alt" else "Ілюстрація: $alt"
                    else -> if (en) "Illustration" else "Ілюстрація"
                },
            )
        }
        return parts.joinToString(". ")
    }
}
