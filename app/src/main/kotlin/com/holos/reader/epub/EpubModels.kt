package com.holos.reader.epub

/**
 * Full EPUB 3 / EPUB 2 domain models optimized for massive 6,000+ chapter web novels.
 */
enum class ReadingStatus(val code: String, val label: String, val labelEn: String) {
    UNREAD("UNREAD", "Непрочитано", "Unread"),
    READING("READING", "Читаю", "Reading"),
    FINISHED("FINISHED", "Прочитано", "Finished");

    fun label(en: Boolean): String = if (en) labelEn else label

    companion object {
        fun fromCode(code: String?): ReadingStatus =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: UNREAD
    }
}

data class BookRecord(
    val id: String,
    val fileName: String,
    val title: String,
    val author: String,
    val description: String = "",
    val language: String = "uk",
    val coverFileName: String? = null,
    val chapterCount: Int = 1,
    val lastChapterIndex: Int = 0,
    val lastBlockIndex: Int = 0,
    val status: ReadingStatus = ReadingStatus.UNREAD,
    val tags: String = "",
    val readingTimeSec: Long = 0L,
    val addedAtMs: Long = System.currentTimeMillis(),
    val lastReadAtMs: Long = 0L,
    val contentSha256: String? = null,
    val parserVersion: Int = 3,
    val sourceSha256: String? = null,
    val sourceCharset: String? = null,
    val importedTitle: String = title,
    val importedAuthor: String = author,
    val importedDescription: String = description,
    val seriesName: String? = null,
    val seriesIndex: Double? = null,
    val importedSeriesName: String? = null,
    val importedSeriesIndex: Double? = null,
    val hasUserMetadataEdits: Boolean = false,
    val collectionIds: List<String> = emptyList(),
) {
    val progressPercent: Int
        get() {
            if (status == ReadingStatus.FINISHED) return 100
            if (chapterCount <= 1) return if (lastBlockIndex > 0) 50 else 0
            return ((lastChapterIndex * 100) / (chapterCount - 1).coerceAtLeast(1)).coerceIn(0, 99)
        }
}

data class ReadingStats(
    val totalBooks: Int,
    val readingBooks: Int,
    val finishedBooks: Int,
    val totalReadingSec: Long,
    val totalChaptersRead: Int,
)

data class SpineItem(
    val index: Int,
    val id: String,
    val href: String,
    val mediaType: String,
    val linear: Boolean = true,
    val mediaOverlayId: String? = null,
    val mediaOverlayHref: String? = null,
    val renditionOverride: SpineRenditionOverride = SpineRenditionOverride(),
)

data class PrintPageEntry(
    val label: String,
    val href: String,
    val spineIndex: Int,
    val fragment: String? = null,
)

data class LandmarkEntry(
    val type: String,
    val title: String,
    val href: String,
    val spineIndex: Int,
    val fragment: String? = null,
)

data class TocEntry(
    val title: String,
    val href: String,
    val spineIndex: Int,
    val depth: Int = 0,
    val fragment: String? = null,
    val generatedTitle: Boolean = false,
) {
    fun effectiveFragment(): String? = fragment?.takeIf { it.isNotBlank() }
}

data class BookmarkRecord(
    val id: Long = 0L,
    val bookId: String,
    val chapterIndex: Int,
    val blockIndex: Int,
    val excerpt: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val locatorJson: String? = null,
)

enum class SpanStyle {
    BOLD,
    ITALIC,
    UNDERLINE,
    STRIKE,
    CODE,
    SUP,
    SUB,
}

data class InlineSpan(
    val start: Int,
    val end: Int,
    val style: SpanStyle,
)

enum class TextDirectionHint {
    LTR,
    RTL,
    AUTO,
}

enum class TextAlignmentHint {
    START,
    END,
    CENTER,
    JUSTIFY,
}

enum class WritingModeHint {
    HORIZONTAL_TB,
    VERTICAL_RL,
    VERTICAL_LR,
}

enum class WhiteSpaceHint {
    NORMAL,
    PRE,
    PRE_WRAP,
    PRE_LINE,
}

data class BlockTypographyStyle(
    val textAlign: TextAlignmentHint? = null,
    val textIndentEm: Float? = null,
    val marginStartEm: Float? = null,
    val marginEndEm: Float? = null,
    val lineHeightMult: Float? = null,
    val fontSizeEm: Float? = null,
    val whiteSpace: WhiteSpaceHint = WhiteSpaceHint.NORMAL,
    val writingMode: WritingModeHint = WritingModeHint.HORIZONTAL_TB,
    val hyphensNone: Boolean = false,
    val isMonospace: Boolean = false,
    val isItalic: Boolean = false,
    val isBold: Boolean = false,
) {
    val preservesLineBreaks: Boolean
        get() = whiteSpace == WhiteSpaceHint.PRE ||
            whiteSpace == WhiteSpaceHint.PRE_WRAP ||
            whiteSpace == WhiteSpaceHint.PRE_LINE

    val preservesSpaces: Boolean
        get() = whiteSpace == WhiteSpaceHint.PRE || whiteSpace == WhiteSpaceHint.PRE_WRAP
}

data class InlineRubySpan(
    val start: Int,
    val end: Int,
    val rubyText: String,
)

data class TableCellMetadata(
    val text: String,
    val isHeader: Boolean = false,
    val rowIndex: Int = 0,
    val colIndex: Int = 0,
    val rowSpan: Int = 1,
    val colSpan: Int = 1,
    val scope: String? = null,
    val hasImage: Boolean = false,
    val imageEntryPath: String? = null,
    val imageAlt: String? = null,
    val isDecorativeImage: Boolean = false,
)

data class CssStyleDiagnostics(
    val parsedRulesCount: Int = 0,
    val unsupportedProperties: List<String> = emptyList(),
    val hasVerticalWritingMode: Boolean = false,
    val hasFontObfuscation: Boolean = false,
)

data class InlineLanguageSpan(
    val start: Int,
    val end: Int,
    val lang: String? = null,
    val dir: TextDirectionHint? = null,
)

data class InlineLink(
    val start: Int,
    val end: Int,
    val href: String,
    val isNoteRef: Boolean = false,
    val isBacklink: Boolean = false,
)

enum class BlockType {
    HEADING_1,
    HEADING_2,
    HEADING_3,
    PARAGRAPH,
    BLOCKQUOTE,
    LIST_ITEM,
    TABLE_ROW,
    IMAGE,
    CAPTION,
    FOOTNOTE,
    HR,
}

data class ReaderBlock(
    val index: Int,
    val type: BlockType,
    val text: String,
    val spans: List<InlineSpan> = emptyList(),
    val imageEntryPath: String? = null,
    val anchorId: String? = null,
    val isDecorativeImage: Boolean = false,
    val lang: String? = null,
    val dir: TextDirectionHint? = null,
    val langSpans: List<InlineLanguageSpan> = emptyList(),
    val links: List<InlineLink> = emptyList(),
    val listDepth: Int = 0,
    val isTableHeader: Boolean = false,
    val imageMapAreas: List<ImageMapArea> = emptyList(),
    val rubySpans: List<InlineRubySpan> = emptyList(),
    val tableCells: List<TableCellMetadata> = emptyList(),
    val tableRowIndex: Int = -1,
    val tableRowCount: Int = 0,
    val tableColumnCount: Int = 0,
    val typography: BlockTypographyStyle = BlockTypographyStyle(),
) {
    val isSpeakable: Boolean
        get() = type != BlockType.HR && type != BlockType.IMAGE && text.isNotBlank()
}

data class ContributorEntry(
    val name: String,
    val role: String? = null,
)

data class PackageDiagnostics(
    val selectedRootfile: String = "",
    val renditionRootfiles: List<String> = emptyList(),
    val fallbackResolutions: Map<String, String> = emptyMap(),
    val fallbackCycles: List<String> = emptyList(),
    val missingFallbacks: List<String> = emptyList(),
    val hasEncryptionXml: Boolean = false,
    val drmProtectedEntries: List<String> = emptyList(),
)

data class PublicationAccessibilityMetadata(
    val accessModes: List<String> = emptyList(),
    val accessModeSufficient: List<String> = emptyList(),
    val accessibilityFeatures: List<String> = emptyList(),
    val accessibilityHazards: List<String> = emptyList(),
    val accessibilitySummary: String? = null,
    val conformsTo: List<String> = emptyList(),
    val certifiedBy: List<String> = emptyList(),
) {
    val hasAnyDeclaration: Boolean
        get() = accessModes.isNotEmpty() ||
            accessModeSufficient.isNotEmpty() ||
            accessibilityFeatures.isNotEmpty() ||
            accessibilityHazards.isNotEmpty() ||
            !accessibilitySummary.isNullOrBlank() ||
            conformsTo.isNotEmpty() ||
            certifiedBy.isNotEmpty()
}

data class ParsedEpubMeta(
    val title: String,
    val author: String,
    val description: String,
    val language: String,
    val coverEntryPath: String?,
    val spine: List<SpineItem>,
    val toc: List<TocEntry>,
    val pageList: List<PrintPageEntry> = emptyList(),
    val landmarks: List<LandmarkEntry> = emptyList(),
    val identifiers: List<String> = emptyList(),
    val uniqueIdentifier: String? = null,
    val alternateTitles: List<String> = emptyList(),
    val contributors: List<ContributorEntry> = emptyList(),
    val languages: List<String> = emptyList(),
    val collections: List<String> = emptyList(),
    val seriesName: String? = null,
    val seriesIndex: Double? = null,
    val diagnostics: PackageDiagnostics = PackageDiagnostics(),
    val accessibility: PublicationAccessibilityMetadata = PublicationAccessibilityMetadata(),
    val rendition: RenditionMetadata = RenditionMetadata(),
    val pageProgressionDirection: TextDirectionHint = TextDirectionHint.AUTO,
)

data class AnchorTextRange(
    val blockIndex: Int,
    val start: Int,
    val end: Int,
)

data class ParsedChapter(
    val blocks: List<ReaderBlock>,
    val anchorToBlock: Map<String, Int> = emptyMap(),
    val anchorRanges: Map<String, AnchorTextRange> = emptyMap(),
    val missingResource: Boolean = false,
    val documentLang: String? = null,
    val documentDir: TextDirectionHint? = null,
    val writingMode: WritingModeHint = WritingModeHint.HORIZONTAL_TB,
    val cssDiagnostics: CssStyleDiagnostics = CssStyleDiagnostics(),
)
