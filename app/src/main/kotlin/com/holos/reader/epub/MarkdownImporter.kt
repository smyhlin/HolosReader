package com.holos.reader.epub

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MarkdownImportException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Bounded Markdown (`.md` / `.markdown`) parser & deterministic EPUB 3 packager (#202).
 *
 * - Enforces safe file-size ([MAX_MD_BYTES]), line-count ([MAX_LINES]), paragraph-length
 *   ([MAX_PARAGRAPH_CHARS]), chapter-count ([MAX_CHAPTERS]), and local-resource bounds.
 * - Supports ATX/Setext headings with deterministic unique anchors & nested EPUB 3 TOC,
 *   blank-line paragraphs vs soft-wrapped lines & hard line breaks, ordered/unordered/nested lists,
 *   blockquotes, fenced code blocks, code spans, backslash escapes, literal formatting characters,
 *   emphasis/strong/strikethrough, inline & reference links, Markdown footnotes (`[^id]`),
 *   and bounded local resource mapping without any external network fetches.
 * - Preserves unmodified original `.md` bytes inside [SOURCE_ENTRY_PATH] (`META-INF/holos-source.md`)
 *   and records stable source identity `urn:holos:md:<sha256>` alongside line/paragraph anchors.
 */
object MarkdownImporter {

    const val MAX_MD_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_LINES: Int = 500_000
    const val MAX_PARAGRAPH_CHARS: Int = 16_384
    const val MAX_CHAPTERS: Int = 2_000
    const val MAX_LOCAL_RESOURCES: Int = 512
    const val MAX_SINGLE_RESOURCE_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_TOTAL_RESOURCE_BYTES: Long = 64L * 1024L * 1024L

    const val SOURCE_ENTRY_PATH = "META-INF/holos-source.md"
    const val SOURCE_META_ENTRY_PATH = "META-INF/holos-source-meta.json"
    private const val NOTES_CHAPTER_ID = "ch_notes"
    private const val NOTES_CHAPTER_HREF = "ch_notes.xhtml"

    private val RE_ATX_HEADING = Regex("""^ {0,3}(#{1,6})(?:[ \t]+(.*?))?[ \t]*#*[ \t]*$""")
    private val RE_SETEXT_H1 = Regex("""^ {0,3}=+[ \t]*$""")
    private val RE_SETEXT_H2 = Regex("""^ {0,3}-+[ \t]*$""")
    private val RE_THEMATIC_BREAK = Regex("""^ {0,3}(?:(\*[ \t]*){3,}|(-[ \t]*){3,}|(_[ \t]*){3,})$""")
    private val RE_FENCE_OPEN = Regex("""^ {0,3}(`{3,}|~{3,})[ \t]*([^`]*?)[ \t]*$""")
    private val RE_UL_ITEM = Regex("""^( *)([-*+])[ \t]+(.*)$""")
    private val RE_OL_ITEM = Regex("""^( *)(\d{1,9})([.)])[ \t]+(.*)$""")
    private val RE_BLOCKQUOTE = Regex("""^ {0,3}> ?(.*)$""")
    private val RE_FOOTNOTE_DEF = Regex("""^ {0,3}\[\^([^\s\]]+)\]:[ \t]*(.*)$""")
    private val RE_REF_LINK_DEF = Regex("""^ {0,3}\[([^\]\^][^\]]*)\]:[ \t]*<?([^\s>]+)>?(?:[ \t]+(?:"([^"]*)"|'([^']*)'|\(([^)]*)\)))?[ \t]*$""")
    private val RE_TASK_PREFIX = Regex("""^\[([ xX])\][ \t]+(.*)$""")
    private val RE_FRONTMATTER_KV = Regex("""^([A-Za-z][A-Za-z0-9_-]*)\s*:\s*(.*)$""")

    private val CYRILLIC_TRANSLIT = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "h", 'ґ' to "g", 'д' to "d",
        'е' to "e", 'є' to "ye", 'ж' to "zh", 'з' to "z", 'и' to "y", 'і' to "i",
        'ї' to "yi", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n",
        'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
        'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch",
        'ь' to "", 'ю' to "yu", 'я' to "ya", 'ё' to "yo", 'ы' to "y", 'э' to "e", 'ъ' to "",
    )

    private val UKRAINIAN_SPECIFIC = setOf('і', 'ї', 'є', 'ґ', 'І', 'Ї', 'Є', 'Ґ')

    private val ESCAPABLE_PUNCT = setOf(
        '\\', '`', '*', '_', '{', '}', '[', ']', '(', ')', '#', '+', '-', '.', '!', '~', '<', '>', '|',
    )

    data class ExtractedMarkdownSource(
        val rawBytes: ByteArray,
        val sourceSha256: String,
    )

    data class PackagedMarkdownResult(
        val sourceSha256: String,
        val charsetName: String,
        val title: String,
        val author: String?,
        val language: String,
        val chapterCount: Int,
        val lineCount: Int,
        val headingCount: Int,
        val footnoteCount: Int,
        val embeddedResourceCount: Int,
        val missingResourceRefs: List<String>,
        val skippedExternalRefs: List<String>,
    )

    private data class Frontmatter(
        val title: String?,
        val author: String?,
        val language: String?,
        val description: String?,
        val bodyStartIndex: Int,
    )

    private data class RefLinkDef(val url: String, val title: String?)
    private data class FootnoteDef(val id: String, val text: String, val startLine: Int)
    private data class EmbeddedResource(val epubHref: String, val mediaType: String, val bytes: ByteArray)
    private data class ListItemSpec(val indent: Int, val ordered: Boolean, val text: String, val startLine: Int)

    private sealed class MdBlock(val startLine: Int) {
        class Heading(val level: Int, val rawText: String, val plainText: String, val anchorId: String, startLine: Int) : MdBlock(startLine)
        class Paragraph(val lines: List<String>, startLine: Int) : MdBlock(startLine)
        class CodeBlock(val language: String?, val code: String, startLine: Int) : MdBlock(startLine)
        class Blockquote(val paragraphs: List<List<String>>, startLine: Int) : MdBlock(startLine)
        class ListBlock(val items: List<ListItemSpec>, startLine: Int) : MdBlock(startLine)
        class ThematicBreak(startLine: Int) : MdBlock(startLine)
    }

    private data class TocNode(
        val title: String,
        val href: String,
        val level: Int,
        val children: MutableList<TocNode> = mutableListOf(),
    )

    private data class ChapterSpec(val id: String, val href: String, val title: String, val bodyHtml: String)

    private class RenderContext(
        val refLinks: Map<String, RefLinkDef>,
        val footnotes: Map<String, FootnoteDef>,
        val headingAnchorToHref: Map<String, String>,
        val localResourceResolver: ((String) -> ByteArray?)?,
    ) {
        val embeddedByNormalizedPath = LinkedHashMap<String, EmbeddedResource>()
        val missingResourceRefs = LinkedHashSet<String>()
        val skippedExternalRefs = LinkedHashSet<String>()
        val referencedFootnotes = LinkedHashMap<String, ReferencedFootnote>()
        private val usedNoteRefIds = HashSet<String>()
        var totalResourceBytes: Long = 0L
        var paragraphCounter: Int = 0
        var currentChapterHref: String = "ch0001.xhtml"

        fun registerFootnoteRef(rawId: String): Pair<Int, Pair<String, String>>? {
            val key = rawId.lowercase(Locale.ROOT)
            val def = footnotes[key] ?: return null
            val existing = referencedFootnotes[key]
            val refId = uniqueAnchor("noteref-${slugify(key)}", usedNoteRefIds)
            if (existing != null) {
                return existing.number to (refId to existing.noteAnchor)
            }
            val num = referencedFootnotes.size + 1
            val noteAnchor = "fn-${slugify(key)}"
            referencedFootnotes[key] = ReferencedFootnote(
                number = num,
                def = def,
                noteAnchor = noteAnchor,
                firstBacklinkHref = "$currentChapterHref#$refId",
            )
            return num to (refId to noteAnchor)
        }

        fun resolveImage(rawSrc: String): ImageResolution {
            val trimmed = rawSrc.trim()
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//") || lower.startsWith("ftp://")) {
                skippedExternalRefs.add(trimmed)
                return ImageResolution.SkippedExternal(trimmed)
            }
            val normalized = normalizeSafeRelativePath(trimmed)
            if (normalized == null) {
                missingResourceRefs.add(trimmed)
                return ImageResolution.UnavailableLocal(trimmed)
            }
            embeddedByNormalizedPath[normalized]?.let { existing ->
                return ImageResolution.Embedded(existing.epubHref)
            }
            val resolver = localResourceResolver
            if (resolver == null || embeddedByNormalizedPath.size >= MAX_LOCAL_RESOURCES) {
                missingResourceRefs.add(trimmed)
                return ImageResolution.UnavailableLocal(trimmed)
            }
            val bytes = runCatching { resolver(normalized) }.getOrNull()
            if (bytes == null || bytes.isEmpty() ||
                bytes.size.toLong() > MAX_SINGLE_RESOURCE_BYTES ||
                totalResourceBytes + bytes.size.toLong() > MAX_TOTAL_RESOURCE_BYTES
            ) {
                missingResourceRefs.add(trimmed)
                return ImageResolution.UnavailableLocal(trimmed)
            }
            val mediaType = detectImageMediaType(normalized, bytes)
            if (mediaType == null) {
                missingResourceRefs.add(trimmed)
                return ImageResolution.UnavailableLocal(trimmed)
            }
            val ext = extensionForMediaType(mediaType)
            val epubHref = "images/res_%03d.%s".format(Locale.ROOT, embeddedByNormalizedPath.size + 1, ext)
            val resource = EmbeddedResource(epubHref = epubHref, mediaType = mediaType, bytes = bytes)
            embeddedByNormalizedPath[normalized] = resource
            totalResourceBytes += bytes.size.toLong()
            return ImageResolution.Embedded(epubHref)
        }
    }

    private data class ReferencedFootnote(
        val number: Int,
        val def: FootnoteDef,
        val noteAnchor: String,
        val firstBacklinkHref: String,
    )

    private sealed class ImageResolution {
        class Embedded(val epubHref: String) : ImageResolution()
        class UnavailableLocal(val originalRef: String) : ImageResolution()
        class SkippedExternal(val originalRef: String) : ImageResolution()
    }

    fun readRawMarkdownFile(file: File): ExtractedMarkdownSource {
        if (!file.exists() || !file.isFile) {
            throw MarkdownImportException("Markdown file does not exist.")
        }
        val len = file.length()
        if (len > MAX_MD_BYTES) {
            throw MarkdownImportException("Markdown file exceeds the ${MAX_MD_BYTES / (1024 * 1024)} MB limit.")
        }
        if (len <= 0L) {
            throw MarkdownImportException("Markdown file is empty.")
        }
        val raw = file.readBytes()
        if (raw.isEmpty()) {
            throw MarkdownImportException("Markdown file is empty.")
        }
        return ExtractedMarkdownSource(rawBytes = raw, sourceSha256 = sha256Hex(raw))
    }

    fun packageToEpub(
        source: ExtractedMarkdownSource,
        displayName: String?,
        outFile: File,
        charsetOverride: String? = null,
        localResourceResolver: ((String) -> ByteArray?)? = null,
    ): PackagedMarkdownResult {
        if (source.rawBytes.isEmpty()) {
            throw MarkdownImportException("Markdown file is empty.")
        }
        if (source.rawBytes.size.toLong() > MAX_MD_BYTES) {
            throw MarkdownImportException("Markdown file exceeds the ${MAX_MD_BYTES / (1024 * 1024)} MB limit.")
        }

        val decoded = try {
            TxtImporter.decodeBytes(source.rawBytes, charsetOverride)
        } catch (e: TxtImportException) {
            throw MarkdownImportException(e.message ?: "Failed to decode Markdown file.", e)
        }

        val normalized = decoded.text.replace("\r\n", "\n").replace('\r', '\n')
        val allLines = normalized.split('\n')
        if (allLines.size > MAX_LINES) {
            throw MarkdownImportException("Markdown file exceeds the maximum of $MAX_LINES lines.")
        }

        val frontmatter = parseFrontmatter(allLines)
        val bodyLines = allLines.subList(frontmatter.bodyStartIndex, allLines.size)
        val baseLineOffset = frontmatter.bodyStartIndex

        val refLinks = LinkedHashMap<String, RefLinkDef>()
        val footnotes = LinkedHashMap<String, FootnoteDef>()
        val filteredLines = extractDefinitions(bodyLines, baseLineOffset, refLinks, footnotes)

        val blocks = parseBlocks(filteredLines)
        if (blocks.isEmpty()) {
            throw MarkdownImportException("Markdown file contains no readable content.")
        }

        val headings = blocks.filterIsInstance<MdBlock.Heading>()
        val title = frontmatter.title?.takeIf { it.isNotBlank() }
            ?: headings.firstOrNull { it.level == 1 }?.plainText?.take(140)
            ?: stripMarkdownExtension(displayName)?.trim()?.takeIf { it.isNotBlank() }
            ?: headings.firstOrNull()?.plainText?.take(140)
            ?: "Untitled Markdown"
        val author = frontmatter.author?.takeIf { it.isNotBlank() }
        val language = frontmatter.language?.takeIf { it.isNotBlank() } ?: detectLanguage(normalized)

        val chapterSlices = splitIntoChapterSlices(blocks, title)

        val headingAnchorToHref = LinkedHashMap<String, String>()
        for (slice in chapterSlices) {
            for (block in slice.blocks) {
                if (block is MdBlock.Heading) {
                    val target = "${slice.href}#${block.anchorId}"
                    headingAnchorToHref[block.anchorId] = target
                    val baseSlug = slugify(block.plainText)
                    if (!headingAnchorToHref.containsKey(baseSlug)) {
                        headingAnchorToHref[baseSlug] = target
                    }
                }
            }
        }

        val ctx = RenderContext(
            refLinks = refLinks,
            footnotes = footnotes,
            headingAnchorToHref = headingAnchorToHref,
            localResourceResolver = localResourceResolver,
        )

        val chapters = mutableListOf<ChapterSpec>()
        for (slice in chapterSlices) {
            ctx.currentChapterHref = slice.href
            val bodyHtml = renderSliceHtml(slice, ctx)
            chapters.add(ChapterSpec(id = slice.id, href = slice.href, title = slice.title, bodyHtml = bodyHtml))
        }

        val tocRoots = buildNestedToc(chapterSlices, title)

        val notesChapter = buildNotesChapter(ctx, language)
        if (notesChapter != null) {
            chapters.add(notesChapter)
            tocRoots.add(TocNode(title = notesChapter.title, href = notesChapter.href, level = 1))
        }

        writeDeterministicEpub(
            outFile = outFile,
            source = source,
            charsetName = decoded.charsetName,
            displayName = displayName,
            title = title,
            author = author,
            description = frontmatter.description,
            language = language,
            chapters = chapters,
            tocRoots = tocRoots,
            resources = ctx.embeddedByNormalizedPath.values.toList(),
            lineCount = allLines.size,
            headingCount = headings.size,
            missingResourceRefs = ctx.missingResourceRefs.toList(),
            skippedExternalRefs = ctx.skippedExternalRefs.toList(),
        )

        return PackagedMarkdownResult(
            sourceSha256 = source.sourceSha256,
            charsetName = decoded.charsetName,
            title = title,
            author = author,
            language = language,
            chapterCount = chapters.size,
            lineCount = allLines.size,
            headingCount = headings.size,
            footnoteCount = ctx.referencedFootnotes.size,
            embeddedResourceCount = ctx.embeddedByNormalizedPath.size,
            missingResourceRefs = ctx.missingResourceRefs.toList(),
            skippedExternalRefs = ctx.skippedExternalRefs.toList(),
        )
    }

    private fun parseFrontmatter(lines: List<String>): Frontmatter {
        if (lines.size < 3 || lines[0].trim() != "---") {
            return Frontmatter(null, null, null, null, 0)
        }
        val maxSearch = minOf(lines.size, 60)
        var closingIdx = -1
        for (i in 1 until maxSearch) {
            val t = lines[i].trim()
            if (t == "---" || t == "...") {
                closingIdx = i
                break
            }
        }
        if (closingIdx <= 1) return Frontmatter(null, null, null, null, 0)
        var title: String? = null
        var author: String? = null
        var language: String? = null
        var description: String? = null
        var validKvCount = 0
        for (i in 1 until closingIdx) {
            val line = lines[i].trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val m = RE_FRONTMATTER_KV.matchEntire(line) ?: continue
            validKvCount++
            val key = m.groupValues[1].lowercase(Locale.ROOT)
            val value = unquoteYaml(m.groupValues[2].trim())
            when (key) {
                "title" -> if (value.isNotEmpty()) title = value
                "author", "creator" -> if (value.isNotEmpty()) author = value
                "lang", "language" -> if (value.isNotEmpty()) language = value
                "description", "summary" -> if (value.isNotEmpty()) description = value
            }
        }
        if (validKvCount == 0) return Frontmatter(null, null, null, null, 0)
        return Frontmatter(title, author, language, description, closingIdx + 1)
    }

    private fun unquoteYaml(s: String): String {
        if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith('\'') && s.endsWith('\'')))) {
            return s.substring(1, s.length - 1).trim()
        }
        return s
    }

    private data class NumberedLine(val lineNo: Int, val text: String)

    private fun extractDefinitions(
        lines: List<String>,
        baseLineOffset: Int,
        refLinks: MutableMap<String, RefLinkDef>,
        footnotes: MutableMap<String, FootnoteDef>,
    ): List<NumberedLine> {
        val out = ArrayList<NumberedLine>(lines.size)
        var inFenceChar: Char? = null
        var inFenceLen = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val lineNo = baseLineOffset + i + 1
            if (inFenceChar != null) {
                out.add(NumberedLine(lineNo, line))
                if (isClosingFence(line, inFenceChar, inFenceLen)) {
                    inFenceChar = null
                    inFenceLen = 0
                }
                i++
                continue
            }
            val fence = RE_FENCE_OPEN.matchEntire(line)
            if (fence != null) {
                val marker = fence.groupValues[1]
                inFenceChar = marker[0]
                inFenceLen = marker.length
                out.add(NumberedLine(lineNo, line))
                i++
                continue
            }
            val fnMatch = RE_FOOTNOTE_DEF.matchEntire(line)
            if (fnMatch != null) {
                val id = fnMatch.groupValues[1].trim()
                val sb = StringBuilder(fnMatch.groupValues[2].trim())
                var j = i + 1
                while (j < lines.size) {
                    val cont = lines[j]
                    if (cont.startsWith("    ") || cont.startsWith("\t")) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(cont.trim())
                        j++
                    } else if (cont.isBlank() && j + 1 < lines.size &&
                        (lines[j + 1].startsWith("    ") || lines[j + 1].startsWith("\t"))
                    ) {
                        j++
                    } else {
                        break
                    }
                }
                val key = id.lowercase(Locale.ROOT)
                if (!footnotes.containsKey(key)) {
                    footnotes[key] = FootnoteDef(id = id, text = sb.toString().trim(), startLine = lineNo)
                }
                i = j
                continue
            }
            val refMatch = RE_REF_LINK_DEF.matchEntire(line)
            if (refMatch != null) {
                val label = normalizeRefLabel(refMatch.groupValues[1])
                val url = refMatch.groupValues[2].trim()
                val title = refMatch.groupValues[3].ifEmpty {
                    refMatch.groupValues[4].ifEmpty { refMatch.groupValues[5] }
                }.takeIf { it.isNotEmpty() }
                if (label.isNotEmpty() && !refLinks.containsKey(label)) {
                    refLinks[label] = RefLinkDef(url = url, title = title)
                }
                i++
                continue
            }
            out.add(NumberedLine(lineNo, line))
            i++
        }
        return out
    }

    private fun parseBlocks(lines: List<NumberedLine>): List<MdBlock> {
        val out = mutableListOf<MdBlock>()
        val usedAnchors = HashSet<String>()
        var i = 0

        fun addHeading(level: Int, rawText: String, startLine: Int) {
            val cleaned = rawText.trim()
            if (cleaned.isEmpty()) return
            val plain = stripInlineMarkdownToPlain(cleaned).ifBlank { cleaned }
            val anchorId = uniqueAnchor(slugify(plain), usedAnchors)
            out.add(MdBlock.Heading(level = level, rawText = cleaned, plainText = plain, anchorId = anchorId, startLine = startLine))
        }

        while (i < lines.size) {
            val cur = lines[i]
            if (cur.text.isBlank()) {
                i++
                continue
            }

            val fence = RE_FENCE_OPEN.matchEntire(cur.text)
            if (fence != null) {
                val marker = fence.groupValues[1]
                val fenceChar = marker[0]
                val fenceLen = marker.length
                val lang = fence.groupValues[2].trim().substringBefore(' ').takeIf { it.isNotEmpty() }
                val codeLines = mutableListOf<String>()
                var j = i + 1
                while (j < lines.size) {
                    if (isClosingFence(lines[j].text, fenceChar, fenceLen)) {
                        j++
                        break
                    }
                    codeLines.add(lines[j].text)
                    j++
                }
                out.add(MdBlock.CodeBlock(language = lang, code = codeLines.joinToString("\n"), startLine = cur.lineNo))
                i = j
                continue
            }

            val atx = RE_ATX_HEADING.matchEntire(cur.text)
            if (atx != null) {
                val level = atx.groupValues[1].length
                val text = atx.groupValues[2].trim()
                if (text.isNotEmpty()) addHeading(level, text, cur.lineNo)
                i++
                continue
            }

            if (RE_THEMATIC_BREAK.matches(cur.text)) {
                out.add(MdBlock.ThematicBreak(cur.lineNo))
                i++
                continue
            }

            if (RE_BLOCKQUOTE.matchEntire(cur.text) != null) {
                val paragraphs = mutableListOf<List<String>>()
                var currentPara = mutableListOf<String>()
                var j = i
                while (j < lines.size) {
                    val m = RE_BLOCKQUOTE.matchEntire(lines[j].text) ?: break
                    val inner = m.groupValues[1]
                    if (inner.isBlank()) {
                        if (currentPara.isNotEmpty()) {
                            paragraphs.add(currentPara)
                            currentPara = mutableListOf()
                        }
                    } else {
                        currentPara.add(inner)
                    }
                    j++
                }
                if (currentPara.isNotEmpty()) paragraphs.add(currentPara)
                if (paragraphs.isNotEmpty()) out.add(MdBlock.Blockquote(paragraphs, cur.lineNo))
                i = j
                continue
            }

            if (matchListItem(cur.text) != null) {
                val items = mutableListOf<ListItemSpec>()
                var j = i
                while (j < lines.size) {
                    val raw = lines[j].text
                    if (raw.isBlank()) {
                        if (j + 1 < lines.size && matchListItem(lines[j + 1].text) != null) {
                            j++
                            continue
                        }
                        break
                    }
                    val itemMatch = matchListItem(raw)
                    if (itemMatch != null) {
                        items.add(ListItemSpec(itemMatch.indent, itemMatch.ordered, itemMatch.text.trim(), lines[j].lineNo))
                        j++
                    } else if (items.isNotEmpty() && !startsNewBlock(raw)) {
                        val last = items.removeAt(items.lastIndex)
                        items.add(last.copy(text = "${last.text} ${raw.trim()}"))
                        j++
                    } else {
                        break
                    }
                }
                if (items.isNotEmpty()) out.add(MdBlock.ListBlock(items, cur.lineNo))
                i = j
                continue
            }

            val paraLines = mutableListOf(cur.text)
            var j = i + 1
            var setextLevel: Int? = null
            while (j < lines.size) {
                val next = lines[j].text
                if (next.isBlank()) break
                if (RE_SETEXT_H1.matches(next)) { setextLevel = 1; j++; break }
                if (RE_SETEXT_H2.matches(next)) { setextLevel = 2; j++; break }
                if (startsNewBlock(next)) break
                paraLines.add(next)
                j++
            }
            if (setextLevel != null) {
                addHeading(setextLevel, paraLines.joinToString(" ") { it.trim() }, cur.lineNo)
            } else {
                addSplitParagraphBlocks(out, paraLines, cur.lineNo)
            }
            i = j
        }
        return out
    }

    private data class ParsedListItem(val indent: Int, val ordered: Boolean, val text: String)

    private fun matchListItem(line: String): ParsedListItem? {
        RE_UL_ITEM.matchEntire(line)?.let { m ->
            return ParsedListItem(m.groupValues[1].length, false, m.groupValues[3])
        }
        RE_OL_ITEM.matchEntire(line)?.let { m ->
            return ParsedListItem(m.groupValues[1].length, true, m.groupValues[4])
        }
        return null
    }

    private fun startsNewBlock(line: String): Boolean =
        RE_FENCE_OPEN.matches(line) || RE_ATX_HEADING.matches(line) ||
            RE_THEMATIC_BREAK.matches(line) || RE_BLOCKQUOTE.matches(line) || matchListItem(line) != null

    private fun isClosingFence(line: String, fenceChar: Char, minLen: Int): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= minLen && trimmed.all { it == fenceChar }
    }

    private fun addSplitParagraphBlocks(out: MutableList<MdBlock>, lines: List<String>, startLine: Int) {
        val totalLen = lines.sumOf { it.length + 1 }
        if (totalLen <= MAX_PARAGRAPH_CHARS) {
            out.add(MdBlock.Paragraph(lines, startLine))
            return
        }
        val joined = lines.joinToString(" ") { it.trim() }
        var offset = 0
        while (offset < joined.length) {
            val end = minOf(offset + MAX_PARAGRAPH_CHARS, joined.length)
            val splitAt = if (end < joined.length) {
                val lastSpace = joined.lastIndexOf(' ', end)
                if (lastSpace > offset + MAX_PARAGRAPH_CHARS / 2) lastSpace else end
            } else end
            val chunk = joined.substring(offset, splitAt).trim()
            if (chunk.isNotEmpty()) out.add(MdBlock.Paragraph(listOf(chunk), startLine))
            offset = if (splitAt == end) end else splitAt + 1
        }
    }

    private data class ChapterSlice(
        val id: String,
        val href: String,
        val title: String,
        val blocks: List<MdBlock>,
        val synthesizeTitleHeading: Boolean,
    )

    private fun splitIntoChapterSlices(blocks: List<MdBlock>, bookTitle: String): List<ChapterSlice> {
        val headings = blocks.withIndex().filter { it.value is MdBlock.Heading }
        if (headings.isEmpty()) {
            return listOf(ChapterSlice("ch0001", "ch0001.xhtml", bookTitle, blocks, synthesizeTitleHeading = true))
        }
        val h1Indices = headings.filter { (it.value as MdBlock.Heading).level == 1 }.map { it.index }
        val h2Indices = headings.filter { (it.value as MdBlock.Heading).level == 2 }.map { it.index }
        val splitIndices: List<Int> = when {
            h1Indices.size >= 2 -> h1Indices
            h2Indices.size >= 2 -> h2Indices
            else -> emptyList()
        }
        if (splitIndices.isEmpty()) {
            return listOf(ChapterSlice("ch0001", "ch0001.xhtml", bookTitle, blocks, synthesizeTitleHeading = false))
        }
        val effectiveSplits = if (splitIndices.size > MAX_CHAPTERS) splitIndices.take(MAX_CHAPTERS) else splitIndices
        val slices = mutableListOf<ChapterSlice>()

        fun addSlice(title: String, sliceBlocks: List<MdBlock>) {
            val idx = slices.size + 1
            val id = "ch%04d".format(Locale.ROOT, idx)
            slices.add(ChapterSlice(id, "$id.xhtml", title, sliceBlocks, synthesizeTitleHeading = false))
        }

        val firstSplit = effectiveSplits.first()
        if (firstSplit > 0) {
            val pre = blocks.subList(0, firstSplit)
            if (pre.isNotEmpty()) {
                val preHeading = pre.firstOrNull { it is MdBlock.Heading } as? MdBlock.Heading
                addSlice(preHeading?.plainText ?: bookTitle, pre)
            }
        }
        for (pos in effectiveSplits.indices) {
            val start = effectiveSplits[pos]
            val end = if (pos + 1 < effectiveSplits.size) effectiveSplits[pos + 1] else blocks.size
            val heading = blocks[start] as MdBlock.Heading
            addSlice(heading.plainText, blocks.subList(start, end))
        }
        return slices
    }

    private fun buildNestedToc(slices: List<ChapterSlice>, bookTitle: String): MutableList<TocNode> {
        val roots = mutableListOf<TocNode>()
        val stack = ArrayDeque<TocNode>()
        for (slice in slices) {
            for (block in slice.blocks) {
                if (block is MdBlock.Heading) {
                    val node = TocNode(block.plainText, "${slice.href}#${block.anchorId}", block.level)
                    while (stack.isNotEmpty() && stack.last().level >= node.level) stack.removeLast()
                    if (stack.isEmpty()) roots.add(node) else stack.last().children.add(node)
                    stack.addLast(node)
                }
            }
        }
        if (roots.isEmpty()) {
            roots.add(TocNode(bookTitle, slices.first().href, 1))
        }
        return roots
    }

    private fun renderSliceHtml(slice: ChapterSlice, ctx: RenderContext): String = buildString {
        if (slice.synthesizeTitleHeading) {
            append("""  <h1 id="ch-1">${xmlEscape(slice.title)}</h1>""").append('\n')
        }
        for (block in slice.blocks) {
            when (block) {
                is MdBlock.Heading -> {
                    val tag = "h${block.level.coerceIn(1, 6)}"
                    append("""  <$tag id="${xmlEscape(block.anchorId)}" data-line="${block.startLine}">${renderInline(block.rawText, ctx)}</$tag>""").append('\n')
                }
                is MdBlock.Paragraph -> {
                    ctx.paragraphCounter++
                    append("""  <p id="p-${ctx.paragraphCounter}" data-line="${block.startLine}">${renderParagraphLines(block.lines, ctx)}</p>""").append('\n')
                }
                is MdBlock.CodeBlock -> {
                    ctx.paragraphCounter++
                    val langAttr = block.language?.let { """ class="language-${xmlEscape(it)}"""" }.orEmpty()
                    append("""  <pre id="p-${ctx.paragraphCounter}" data-line="${block.startLine}"><code$langAttr>${xmlEscape(block.code)}</code></pre>""").append('\n')
                }
                is MdBlock.Blockquote -> {
                    append("""  <blockquote data-line="${block.startLine}">""").append('\n')
                    for (para in block.paragraphs) {
                        ctx.paragraphCounter++
                        append("""    <p id="p-${ctx.paragraphCounter}">${renderParagraphLines(para, ctx)}</p>""").append('\n')
                    }
                    append("  </blockquote>\n")
                }
                is MdBlock.ListBlock -> renderListHtml(block.items, ctx, this)
                is MdBlock.ThematicBreak -> append("""  <hr class="scene-break"/>""").append('\n')
            }
        }
    }

    private fun renderListHtml(items: List<ListItemSpec>, ctx: RenderContext, sb: StringBuilder) {
        if (items.isEmpty()) return
        data class OpenList(val indent: Int, val tag: String)
        val stack = ArrayDeque<OpenList>()
        fun openList(indent: Int, ordered: Boolean) {
            val tag = if (ordered) "ol" else "ul"
            stack.addLast(OpenList(indent, tag))
            sb.append("  ".repeat(stack.size)).append("<$tag>\n")
        }
        fun closeTop() {
            val closed = stack.removeLast()
            sb.append("  ".repeat(stack.size + 1)).append("</${closed.tag}>\n")
        }
        for (item in items) {
            val tag = if (item.ordered) "ol" else "ul"
            if (stack.isEmpty() || item.indent > stack.last().indent + 1) {
                openList(item.indent, item.ordered)
            } else {
                while (stack.size > 1 && item.indent < stack.last().indent) closeTop()
                if (stack.last().tag != tag && item.indent == stack.last().indent) {
                    closeTop()
                    openList(item.indent, item.ordered)
                }
            }
            ctx.paragraphCounter++
            val taskMatch = RE_TASK_PREFIX.matchEntire(item.text)
            val displayRaw = if (taskMatch != null) {
                val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
                (if (checked) "☑ " else "☐ ") + taskMatch.groupValues[2]
            } else item.text
            sb.append("  ".repeat(stack.size + 1))
                .append("""<li id="p-${ctx.paragraphCounter}" data-line="${item.startLine}">""")
                .append(renderInline(displayRaw, ctx))
                .append("</li>\n")
        }
        while (stack.isNotEmpty()) closeTop()
    }

    private fun buildNotesChapter(ctx: RenderContext, language: String): ChapterSpec? {
        if (ctx.referencedFootnotes.isEmpty()) return null
        val notesTitle = if (language == "uk" || language == "ru") "Примітки" else "Notes"
        ctx.currentChapterHref = NOTES_CHAPTER_HREF
        val bodyHtml = buildString {
            append("""  <h1 id="notes-root">${xmlEscape(notesTitle)}</h1>""").append('\n')
            for (ref in ctx.referencedFootnotes.values) {
                val rendered = renderInline(ref.def.text, ctx)
                append("""  <aside epub:type="footnote" id="${xmlEscape(ref.noteAnchor)}" data-line="${ref.def.startLine}">""")
                append("""<p class="footnote"><strong>[${ref.number}]</strong> $rendered <a epub:type="backlink" href="${xmlEscape(ref.firstBacklinkHref)}">↩</a></p>""")
                append("</aside>\n")
            }
        }
        return ChapterSpec(NOTES_CHAPTER_ID, NOTES_CHAPTER_HREF, notesTitle, bodyHtml)
    }

    private fun renderParagraphLines(lines: List<String>, ctx: RenderContext): String {
        if (lines.size == 1) return renderInline(lines[0].trim(), ctx)
        val sb = StringBuilder()
        for (idx in lines.indices) {
            val raw = lines[idx]
            val hasHardBreak = idx < lines.lastIndex && (raw.endsWith("  ") || (raw.endsWith("\\") && !raw.endsWith("\\\\")))
            val cleaned = if (hasHardBreak && raw.endsWith("\\")) raw.dropLast(1).trim() else raw.trim()
            if (idx > 0 && sb.isNotEmpty() && !sb.endsWith("<br/>")) sb.append(' ')
            sb.append(renderInline(cleaned, ctx))
            if (hasHardBreak) sb.append("<br/>")
        }
        return sb.toString()
    }

    private fun renderInline(input: String, ctx: RenderContext? = null): String {
        val sb = StringBuilder(input.length + 16)
        val n = input.length
        var i = 0
        while (i < n) {
            val ch = input[i]
            if (ch == '\\' && i + 1 < n && input[i + 1] in ESCAPABLE_PUNCT) {
                sb.append(xmlEscapeChar(input[i + 1]))
                i += 2
                continue
            }
            if (ch == '`') {
                var tickCount = 0
                while (i + tickCount < n && input[i + tickCount] == '`') tickCount++
                val closeIdx = findClosingBackticks(input, i + tickCount, tickCount)
                if (closeIdx >= 0) {
                    var code = input.substring(i + tickCount, closeIdx)
                    if (code.length >= 2 && code.startsWith(' ') && code.endsWith(' ') && code.any { it != ' ' }) {
                        code = code.substring(1, code.length - 1)
                    }
                    sb.append("<code>").append(xmlEscape(code)).append("</code>")
                    i = closeIdx + tickCount
                    continue
                } else {
                    repeat(tickCount) { sb.append('`') }
                    i += tickCount
                    continue
                }
            }
            if (ch == '!' && i + 1 < n && input[i + 1] == '[') {
                val parsed = parseBracketLink(input, i + 1, ctx?.refLinks ?: emptyMap())
                if (parsed != null) {
                    val altPlain = stripInlineMarkdownToPlain(parsed.label)
                    if (ctx != null) {
                        when (val res = ctx.resolveImage(parsed.url)) {
                            is ImageResolution.Embedded ->
                                sb.append("""<img src="${xmlEscape(res.epubHref)}" alt="${xmlEscape(altPlain)}"/>""")
                            is ImageResolution.UnavailableLocal -> {
                                val fallback = altPlain.ifBlank { res.originalRef }
                                sb.append("""<span class="md-image-fallback">[Image unavailable offline: ${xmlEscape(fallback)}]</span>""")
                            }
                            is ImageResolution.SkippedExternal -> {
                                val fallback = altPlain.ifBlank { res.originalRef }
                                sb.append("""<span class="md-image-fallback">[External image omitted offline: ${xmlEscape(fallback)}]</span>""")
                            }
                        }
                    } else {
                        sb.append(xmlEscape(altPlain))
                    }
                    i = parsed.nextIndex
                    continue
                }
            }
            if (ch == '[' && i + 2 < n && input[i + 1] == '^' && ctx != null) {
                val close = input.indexOf(']', i + 2)
                if (close > i + 2) {
                    val fnId = input.substring(i + 2, close)
                    if (fnId.none { it.isWhitespace() || it == '[' }) {
                        val reg = ctx.registerFootnoteRef(fnId)
                        if (reg != null) {
                            val (num, pair) = reg
                            val (refId, noteAnchor) = pair
                            sb.append("""<a id="${xmlEscape(refId)}" epub:type="noteref" href="${xmlEscape("$NOTES_CHAPTER_HREF#$noteAnchor")}"><sup>[$num]</sup></a>""")
                            i = close + 1
                            continue
                        }
                    }
                }
            }
            if (ch == '[') {
                val parsed = parseBracketLink(input, i, ctx?.refLinks ?: emptyMap())
                if (parsed != null) {
                    val resolvedHref = resolveLinkHref(parsed.url, ctx)
                    val labelHtml = renderInline(parsed.label, ctx)
                    if (resolvedHref != null) {
                        sb.append("""<a href="${xmlEscape(resolvedHref)}">$labelHtml</a>""")
                    } else {
                        sb.append(labelHtml)
                    }
                    i = parsed.nextIndex
                    continue
                }
            }
            if (ch == '<') {
                val close = input.indexOf('>', i + 1)
                if (close > i + 1) {
                    val candidate = input.substring(i + 1, close)
                    val lower = candidate.lowercase(Locale.ROOT)
                    if ((lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) &&
                        candidate.none { it.isWhitespace() }
                    ) {
                        val display = if (lower.startsWith("mailto:")) candidate.drop(7) else candidate
                        sb.append("""<a href="${xmlEscape(candidate)}">${xmlEscape(display)}</a>""")
                        i = close + 1
                        continue
                    }
                }
            }
            if (ch == '~' && i + 1 < n && input[i + 1] == '~') {
                val close = findClosingDelimiter(input, i + 2, "~~", checkWordBoundary = false)
                if (close > i + 2) {
                    sb.append("<del>").append(renderInline(input.substring(i + 2, close), ctx)).append("</del>")
                    i = close + 2
                    continue
                }
            }
            if (ch == '*' || ch == '_') {
                val isUnderscore = ch == '_'
                val prevAlnum = i > 0 && input[i - 1].isLetterOrDigit()
                if (!isUnderscore || !prevAlnum) {
                    val runLen = when {
                        i + 2 < n && input[i + 1] == ch && input[i + 2] == ch -> 3
                        i + 1 < n && input[i + 1] == ch -> 2
                        else -> 1
                    }
                    val delim = ch.toString().repeat(runLen)
                    val close = findClosingDelimiter(input, i + runLen, delim, checkWordBoundary = isUnderscore)
                    if (close > i + runLen) {
                        val inner = renderInline(input.substring(i + runLen, close), ctx)
                        when (runLen) {
                            3 -> sb.append("<strong><em>").append(inner).append("</em></strong>")
                            2 -> sb.append("<strong>").append(inner).append("</strong>")
                            else -> sb.append("<em>").append(inner).append("</em>")
                        }
                        i = close + runLen
                        continue
                    }
                }
            }
            sb.append(xmlEscapeChar(ch))
            i++
        }
        return sb.toString()
    }

    private data class ParsedLink(val label: String, val url: String, val nextIndex: Int)

    private fun parseBracketLink(input: String, openBracketIdx: Int, refLinks: Map<String, RefLinkDef>): ParsedLink? {
        val n = input.length
        var depth = 0
        var i = openBracketIdx
        var closeBracket = -1
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) { i += 2; continue }
            if (c == '`') {
                var ticks = 0
                while (i + ticks < n && input[i + ticks] == '`') ticks++
                val closeTicks = findClosingBackticks(input, i + ticks, ticks)
                i = if (closeTicks >= 0) closeTicks + ticks else i + ticks
                continue
            }
            if (c == '[') depth++
            else if (c == ']') {
                depth--
                if (depth == 0) { closeBracket = i; break }
            }
            i++
        }
        if (closeBracket < 0) return null
        val label = input.substring(openBracketIdx + 1, closeBracket)
        val after = closeBracket + 1
        if (after >= n) return null

        if (input[after] == '(') {
            var p = after + 1
            var parenDepth = 1
            while (p < n && parenDepth > 0) {
                val c = input[p]
                if (c == '\\' && p + 1 < n) { p += 2; continue }
                if (c == '(') parenDepth++ else if (c == ')') parenDepth--
                if (parenDepth > 0) p++
            }
            if (parenDepth != 0) return null
            val url = extractLinkDestination(input.substring(after + 1, p).trim())
            if (url.isEmpty()) return null
            return ParsedLink(label, url, p + 1)
        }

        if (input[after] == '[') {
            val closeRef = input.indexOf(']', after + 1)
            if (closeRef > after) {
                val rawRef = input.substring(after + 1, closeRef).trim()
                val def = refLinks[normalizeRefLabel(rawRef.ifEmpty { label })] ?: return null
                return ParsedLink(label, def.url, closeRef + 1)
            }
        }
        return null
    }

    private fun extractLinkDestination(raw: String): String {
        if (raw.isEmpty()) return ""
        if (raw.startsWith('<')) {
            val end = raw.indexOf('>')
            if (end > 1) return raw.substring(1, end).trim()
        }
        var end = 0
        while (end < raw.length && !raw[end].isWhitespace()) end++
        return raw.substring(0, end)
    }

    private fun resolveLinkHref(rawUrl: String, ctx: RenderContext?): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("javascript:") || lower.startsWith("vbscript:") || lower.startsWith("data:")) return null
        if (trimmed.startsWith("#")) {
            val frag = trimmed.drop(1).trim()
            if (frag.isEmpty()) return null
            val slug = slugify(frag)
            return ctx?.headingAnchorToHref?.get(frag)
                ?: ctx?.headingAnchorToHref?.get(slug)
                ?: "#$slug"
        }
        return trimmed
    }

    private fun findClosingBackticks(input: String, start: Int, count: Int): Int {
        val n = input.length
        var i = start
        while (i < n) {
            if (input[i] == '`') {
                var run = 0
                while (i + run < n && input[i + run] == '`') run++
                if (run == count) return i
                i += run
            } else i++
        }
        return -1
    }

    private fun findClosingDelimiter(input: String, start: Int, delim: String, checkWordBoundary: Boolean): Int {
        val n = input.length
        if (start >= n || input[start].isWhitespace()) return -1
        val dLen = delim.length
        var i = start
        while (i <= n - dLen) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) { i += 2; continue }
            if (c == '`') {
                var ticks = 0
                while (i + ticks < n && input[i + ticks] == '`') ticks++
                val close = findClosingBackticks(input, i + ticks, ticks)
                i = if (close >= 0) close + ticks else i + ticks
                continue
            }
            if (input.startsWith(delim, i)) {
                val prevWs = i > start && input[i - 1].isWhitespace()
                val nextAlnum = checkWordBoundary && (i + dLen < n && input[i + dLen].isLetterOrDigit())
                if (!prevWs && !nextAlnum) return i
            }
            i++
        }
        return -1
    }

    private fun stripInlineMarkdownToPlain(text: String): String =
        renderInline(text, ctx = null)
            .replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .trim()

    private fun normalizeSafeRelativePath(raw: String): String? {
        val cleaned = raw.substringBefore('#').substringBefore('?').trim().replace('\\', '/')
        if (cleaned.isEmpty() || cleaned.startsWith("/") || cleaned.contains(':')) return null
        val parts = ArrayDeque<String>()
        for (seg in cleaned.split('/')) {
            when (seg) {
                "", "." -> continue
                ".." -> return null
                else -> parts.addLast(seg)
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("/")
    }

    private fun detectImageMediaType(path: String, bytes: ByteArray): String? {
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return "image/jpeg"
        if (bytes.size >= 6 && (String(bytes, 0, 6, Charsets.US_ASCII) == "GIF87a" || String(bytes, 0, 6, Charsets.US_ASCII) == "GIF89a")) return "image/gif"
        if (bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP") return "image/webp"
        if (path.lowercase(Locale.ROOT).endsWith(".svg") && String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).contains("<svg", ignoreCase = true)) {
            return "image/svg+xml"
        }
        return null
    }

    private fun extensionForMediaType(mediaType: String): String = when (mediaType) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/svg+xml" -> "svg"
        else -> "bin"
    }

    private fun writeDeterministicEpub(
        outFile: File,
        source: ExtractedMarkdownSource,
        charsetName: String,
        displayName: String?,
        title: String,
        author: String?,
        description: String?,
        language: String,
        chapters: List<ChapterSpec>,
        tocRoots: List<TocNode>,
        resources: List<EmbeddedResource>,
        lineCount: Int,
        headingCount: Int,
        missingResourceRefs: List<String>,
        skippedExternalRefs: List<String>,
    ) {
        val escapedTitle = xmlEscape(title)
        val escapedLang = xmlEscape(language)
        val manifestXml = buildString {
            append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            for (ch in chapters) {
                append("""    <item id="${xmlEscape(ch.id)}" href="${xmlEscape(ch.href)}" media-type="application/xhtml+xml"/>""").append('\n')
            }
            resources.forEachIndexed { idx, res ->
                append("""    <item id="res_${idx + 1}" href="${xmlEscape(res.epubHref)}" media-type="${xmlEscape(res.mediaType)}"/>""").append('\n')
            }
        }
        val spineXml = buildString {
            for (ch in chapters) append("""    <itemref idref="${xmlEscape(ch.id)}"/>""").append('\n')
        }
        val creatorXml = author?.let { "\n    <dc:creator>${xmlEscape(it)}</dc:creator>" }.orEmpty()
        val descXml = description?.let { "\n    <dc:description>${xmlEscape(it)}</dc:description>" }.orEmpty()
        val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:md:${source.sourceSha256}</dc:identifier>
    <dc:title>$escapedTitle</dc:title>$creatorXml$descXml
    <dc:language>$escapedLang</dc:language>
  </metadata>
  <manifest>
$manifestXml  </manifest>
  <spine>
$spineXml  </spine>
</package>"""

        val navXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">""").append('\n')
            append("""<head><title>$escapedTitle</title></head>""").append('\n')
            append("""<body><nav epub:type="toc"><ol>""").append('\n')
            for (root in tocRoots) writeTocNode(root, this)
            append("""</ol></nav></body></html>""")
        }

        val sourceMetaJson = buildString {
            append('{')
            append(""""sourceFormat":"markdown",""")
            append(""""sourceIdentity":${jsonString("urn:holos:md:${source.sourceSha256}")},""")
            append(""""sourceSha256":${jsonString(source.sourceSha256)},""")
            append(""""charset":${jsonString(charsetName)},""")
            append(""""originalFileName":${jsonString(displayName ?: "")},""")
            append(""""chapterCount":${chapters.size},""")
            append(""""lineCount":$lineCount,""")
            append(""""headingCount":$headingCount,""")
            append(""""embeddedResourceCount":${resources.size},""")
            append(""""missingResourceRefs":[""")
            missingResourceRefs.forEachIndexed { idx, ref -> if (idx > 0) append(','); append(jsonString(ref)) }
            append("""],"skippedExternalRefs":[""")
            skippedExternalRefs.forEachIndexed { idx, ref -> if (idx > 0) append(','); append(jsonString(ref)) }
            append("]}")
        }

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            fun putBytes(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name).apply { time = 0L })
                zos.write(bytes)
                zos.closeEntry()
            }
            fun putText(name: String, text: String) = putBytes(name, text.toByteArray(Charsets.UTF_8))

            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                time = 0L
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            })
            zos.write(mimeBytes)
            zos.closeEntry()

            putText("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            putBytes(SOURCE_ENTRY_PATH, source.rawBytes)
            putText(SOURCE_META_ENTRY_PATH, sourceMetaJson)
            putText("OEBPS/package.opf", opfXml)
            putText("OEBPS/nav.xhtml", navXml)
            for (ch in chapters) {
                putText("OEBPS/${ch.href}", """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>${xmlEscape(ch.title)}</title></head>
<body>
${ch.bodyHtml}</body>
</html>""")
            }
            for (res in resources) putBytes("OEBPS/${res.epubHref}", res.bytes)
        }
    }

    private fun writeTocNode(node: TocNode, sb: StringBuilder) {
        sb.append("""<li><a href="${xmlEscape(node.href)}">${xmlEscape(node.title)}</a>""")
        if (node.children.isNotEmpty()) {
            sb.append("<ol>")
            for (child in node.children) writeTocNode(child, sb)
            sb.append("</ol>")
        }
        sb.append("</li>\n")
    }

    internal fun slugify(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastDash = false
        for (ch in raw.lowercase(Locale.ROOT)) {
            val translit = CYRILLIC_TRANSLIT[ch]
            if (translit != null) {
                if (translit.isNotEmpty()) { sb.append(translit); lastDash = false }
            } else if (ch in 'a'..'z' || ch in '0'..'9') {
                sb.append(ch); lastDash = false
            } else if (!lastDash && sb.isNotEmpty()) {
                sb.append('-'); lastDash = true
            }
        }
        val trimmed = sb.toString().trim('-').take(64)
        if (trimmed.isEmpty()) return "section"
        return if (trimmed[0] in 'a'..'z') trimmed else "h-$trimmed"
    }

    private fun uniqueAnchor(base: String, used: MutableSet<String>): String {
        val cleanBase = base.ifBlank { "section" }
        if (used.add(cleanBase)) return cleanBase
        var suffix = 2
        while (true) {
            val candidate = "$cleanBase-$suffix"
            if (used.add(candidate)) return candidate
            suffix++
        }
    }

    private fun normalizeRefLabel(raw: String): String =
        raw.trim().replace(Regex("""\s+"""), " ").lowercase(Locale.ROOT)

    private fun detectLanguage(text: String): String {
        var cyrillicCount = 0
        var ukSpecificCount = 0
        val limit = minOf(text.length, 32_768)
        for (i in 0 until limit) {
            val ch = text[i]
            if (ch in UKRAINIAN_SPECIFIC) { ukSpecificCount++; cyrillicCount++ }
            else if (ch in '\u0410'..'\u044F' || ch == 'ё' || ch == 'Ё') cyrillicCount++
        }
        return when {
            ukSpecificCount > 0 -> "uk"
            cyrillicCount > 10 -> "ru"
            else -> "en"
        }
    }

    private fun stripMarkdownExtension(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return when {
            base.endsWith(".markdown", ignoreCase = true) -> base.dropLast(9)
            base.endsWith(".md", ignoreCase = true) -> base.dropLast(3)
            base.endsWith(".mdown", ignoreCase = true) -> base.dropLast(6)
            base.endsWith(".mkd", ignoreCase = true) -> base.dropLast(4)
            else -> base
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun xmlEscapeChar(ch: Char): String = when (ch) {
        '&' -> "&amp;"
        '<' -> "&lt;"
        '>' -> "&gt;"
        '"' -> "&quot;"
        else -> ch.toString()
    }

    private fun xmlEscape(value: String): String = buildString(value.length) {
        value.codePoints().forEachOrdered { code ->
            when (code) {
                '&'.code -> append("&amp;")
                '<'.code -> append("&lt;")
                '>'.code -> append("&gt;")
                '"'.code -> append("&quot;")
                9, 10, 13, in 0x20..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> appendCodePoint(code)
            }
        }
    }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
