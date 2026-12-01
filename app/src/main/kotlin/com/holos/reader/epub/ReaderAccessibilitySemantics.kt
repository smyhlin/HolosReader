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

    data class TextBlockSemantics(
        val isHeading: Boolean,
        val contentDescription: String?,
        val stateDescription: String?,
        val isDecorative: Boolean,
    )

    /** Heading semantics apply strictly to HEADING_1..HEADING_3; all other recycled rows reset to false. */
    fun isHeading(type: BlockType): Boolean =
        type == BlockType.HEADING_1 || type == BlockType.HEADING_2 || type == BlockType.HEADING_3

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
            )
        }
        return TextBlockSemantics(
            isHeading = isHeading(block.type),
            contentDescription = null,
            stateDescription = if (block.type == BlockType.FOOTNOTE) {
                if (en) "Footnote" else "Примітка"
            } else {
                null
            },
            isDecorative = false,
        )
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
