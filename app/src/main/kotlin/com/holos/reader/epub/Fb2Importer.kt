package com.holos.reader.epub

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

class Fb2ImportException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * FictionBook 2 (`.fb2` and single-book `.fb2.zip`) parser & deterministic EPUB 3 packager (#208).
 *
 * - Enforces bounded archive/file limits (max 256 ZIP entries, max 32 MiB uncompressed FB2 XML,
 *   path traversal & multi-book archive rejection).
 * - Decodes UTF-8, windows-1251, KOI8-U/KOI8-R, UTF-16, ISO-8859-1/5, IBM866 strictly and
 *   surfaces an explicit error for unsupported encodings.
 * - Maps FB2 metadata, coverpage, nested sections, poems, epigraphs, citations, tables,
 *   embedded binary illustrations (with graceful fallback for missing binary refs), and
 *   `<body name="notes">` footnotes into deterministic EPUB 3 chapters + nested TOC + anchors.
 * - Preserves unmodified original FB2 source bytes inside `META-INF/holos-source.fb2` and computes
 *   stable publication identity (`sourceSha256`) from the raw FB2 payload bytes so `.fb2` and
 *   single-book `.fb2.zip` wrapping the same book share one deterministic identity.
 */
object Fb2Importer {

    const val MAX_FB2_XML_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_ZIP_ENTRIES: Int = 256
    const val MAX_BINARY_DECODED_BYTES: Int = 12 * 1024 * 1024
    const val MAX_TOTAL_BINARY_BYTES: Long = 64L * 1024L * 1024L

    const val SOURCE_ENTRY_PATH = "META-INF/holos-source.fb2"
    const val SOURCE_META_ENTRY_PATH = "META-INF/holos-source-meta.json"

    private val SUPPORTED_ENCODINGS = mapOf(
        "utf-8" to "UTF-8",
        "utf8" to "UTF-8",
        "windows-1251" to "windows-1251",
        "cp1251" to "windows-1251",
        "win-1251" to "windows-1251",
        "win1251" to "windows-1251",
        "koi8-r" to "KOI8-R",
        "koi8-u" to "KOI8-U",
        "utf-16" to "UTF-16",
        "utf-16le" to "UTF-16LE",
        "utf-16be" to "UTF-16BE",
        "iso-8859-1" to "ISO-8859-1",
        "latin1" to "ISO-8859-1",
        "iso-8859-5" to "ISO-8859-5",
        "ibm866" to "IBM866",
        "cp866" to "IBM866",
        "us-ascii" to "US-ASCII",
        "ascii" to "US-ASCII",
    )

    private val RE_XML_DECL = Regex("""<\?xml\b([^?]*)\?>""", RegexOption.IGNORE_CASE)
    private val RE_ENCODING_ATTR = Regex("""\bencoding\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val RE_DOCTYPE_OR_ENTITY = Regex("""<!(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val RE_WS = Regex("""\s+""")

    data class ExtractedFb2Source(
        val rawBytes: ByteArray,
        val sourceSha256: String,
        val sourceFormat: String,
        val innerEntryName: String?,
    )

    data class DecodedFb2Xml(
        val xml: String,
        val charsetName: String,
    )

    data class PackagedFb2Result(
        val sourceSha256: String,
        val sourceFormat: String,
        val charsetName: String,
        val title: String,
        val author: String,
        val language: String,
        val chapterCount: Int,
        val missingImageRefs: List<String>,
    )

    private data class BinaryAsset(
        val id: String,
        val mediaType: String,
        val epubHref: String,
        val bytes: ByteArray,
    )

    private data class TocNode(
        val title: String,
        val href: String,
        val children: MutableList<TocNode> = mutableListOf(),
    )

    private data class ChapterSpec(
        val id: String,
        val href: String,
        val title: String,
        val bodyHtml: String,
        val tocNode: TocNode,
    )

    /**
     * Inspects a non-EPUB ZIP archive and extracts the single eligible `.fb2` entry under
     * strict entry-count, path-safety, and uncompressed byte bounds.
     */
    fun extractSingleFb2FromZip(zipFile: File): ExtractedFb2Source {
        try {
            ZipFile(zipFile).use { zip ->
                val eligible = mutableListOf<ZipEntry>()
                var entryCount = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw Fb2ImportException(
                            "ZIP archive exceeds the maximum of $MAX_ZIP_ENTRIES entries.",
                        )
                    }
                    val entry = entries.nextElement()
                    val name = entry.name ?: continue
                    if (name.startsWith("/") || name.split('/', '\\').any { it == ".." }) {
                        throw Fb2ImportException("ZIP archive contains an unsafe path: $name")
                    }
                    if (entry.isDirectory) continue
                    val normalized = name.replace('\\', '/')
                    val base = normalized.substringAfterLast('/')
                    if (normalized.startsWith("__MACOSX/", ignoreCase = true) || base.startsWith("._")) {
                        continue
                    }
                    if (base.endsWith(".fb2", ignoreCase = true)) {
                        eligible.add(entry)
                    }
                }

                when (eligible.size) {
                    0 -> throw Fb2ImportException(
                        "ZIP archive contains no FB2 book (.fb2). Only single-book FB2.ZIP and EPUB files are supported.",
                    )
                    1 -> {
                        val entry = eligible.first()
                        if (entry.size > MAX_FB2_XML_BYTES) {
                            throw Fb2ImportException(
                                "FB2 file inside ZIP archive exceeds the ${MAX_FB2_XML_BYTES / (1024 * 1024)} MB limit.",
                            )
                        }
                        val rawBytes = readBoundedEntry(zip, entry, MAX_FB2_XML_BYTES)
                        if (rawBytes.isEmpty()) {
                            throw Fb2ImportException("FB2 file '${entry.name}' inside ZIP archive is empty.")
                        }
                        return ExtractedFb2Source(
                            rawBytes = rawBytes,
                            sourceSha256 = sha256Hex(rawBytes),
                            sourceFormat = "fb2.zip",
                            innerEntryName = entry.name,
                        )
                    }
                    else -> {
                        val preview = eligible.take(3).joinToString(", ") { it.name.substringAfterLast('/') }
                        throw Fb2ImportException(
                            "ZIP archive contains ${eligible.size} FB2 books ($preview). Only single-book FB2.ZIP archives are supported.",
                        )
                    }
                }
            }
        } catch (e: Fb2ImportException) {
            throw e
        } catch (e: ZipException) {
            throw Fb2ImportException("Invalid or corrupt ZIP archive: ${e.message ?: "unable to open"}", e)
        } catch (e: Exception) {
            throw Fb2ImportException("Unable to read FB2.ZIP archive: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    fun readRawFb2File(fb2File: File): ExtractedFb2Source {
        if (!fb2File.isFile || fb2File.length() <= 0L) {
            throw Fb2ImportException("FB2 file is empty.")
        }
        if (fb2File.length() > MAX_FB2_XML_BYTES) {
            throw Fb2ImportException(
                "FB2 file exceeds the ${MAX_FB2_XML_BYTES / (1024 * 1024)} MB limit.",
            )
        }
        val bytes = fb2File.readBytes()
        return ExtractedFb2Source(
            rawBytes = bytes,
            sourceSha256 = sha256Hex(bytes),
            sourceFormat = "fb2",
            innerEntryName = fb2File.name,
        )
    }

    /**
     * Detects BOM and XML declaration encoding, rejects unsupported encodings explicitly,
     * and decodes the FB2 XML strictly so Cyrillic (`UTF-8`, `windows-1251`, `KOI8-U/R`, `UTF-16`)
     * is never silently corrupted.
     */
    fun decodeFb2Xml(rawBytes: ByteArray): DecodedFb2Xml {
        if (rawBytes.isEmpty()) throw Fb2ImportException("FB2 document is empty.")

        var offset = 0
        var bomCharset: String? = null
        if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() &&
            rawBytes[1] == 0xBB.toByte() &&
            rawBytes[2] == 0xBF.toByte()
        ) {
            bomCharset = "UTF-8"
            offset = 3
        } else if (rawBytes.size >= 2 &&
            rawBytes[0] == 0xFF.toByte() &&
            rawBytes[1] == 0xFE.toByte()
        ) {
            bomCharset = "UTF-16LE"
            offset = 2
        } else if (rawBytes.size >= 2 &&
            rawBytes[0] == 0xFE.toByte() &&
            rawBytes[1] == 0xFF.toByte()
        ) {
            bomCharset = "UTF-16BE"
            offset = 2
        }

        val headerLen = minOf(rawBytes.size - offset, 512)
        val headerProbe = when (bomCharset) {
            "UTF-16LE" -> String(rawBytes, offset, headerLen, Charsets.UTF_16LE)
            "UTF-16BE" -> String(rawBytes, offset, headerLen, Charsets.UTF_16BE)
            else -> String(rawBytes, offset, headerLen, Charsets.ISO_8859_1)
        }
        val declaredRaw = RE_XML_DECL.find(headerProbe)?.let { decl ->
            RE_ENCODING_ATTR.find(decl.groupValues[1])?.groupValues?.get(1)?.trim()
        }

        val resolvedName = if (!declaredRaw.isNullOrBlank()) {
            val normalized = declaredRaw.lowercase(Locale.ROOT)
            SUPPORTED_ENCODINGS[normalized]
                ?: throw Fb2ImportException(
                    "Unsupported FB2 encoding: '$declaredRaw'. Supported encodings: UTF-8, windows-1251, KOI8-U, KOI8-R, UTF-16.",
                )
        } else {
            bomCharset ?: "UTF-8"
        }

        val charset = try {
            Charset.forName(resolvedName)
        } catch (e: Exception) {
            throw Fb2ImportException("Unsupported FB2 encoding: '$resolvedName'.", e)
        }

        val decoded = try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(rawBytes, offset, rawBytes.size - offset)).toString()
        } catch (e: Exception) {
            throw Fb2ImportException(
                "FB2 file could not be decoded as $resolvedName (invalid byte sequence for declared encoding).",
                e,
            )
        }

        // Normalize XML declaration to UTF-8 so DOM parser reads the decoded String cleanly
        val normalizedXml = RE_XML_DECL.replaceFirst(decoded, """<?xml version="1.0" encoding="UTF-8"?>""")
        return DecodedFb2Xml(normalizedXml, resolvedName)
    }

    /**
     * Converts an extracted FB2 source into a deterministic EPUB 3 package on disk,
     * preserving the unmodified original FB2 bytes at `META-INF/holos-source.fb2`.
     */
    fun packageToEpub(
        source: ExtractedFb2Source,
        displayName: String?,
        outFile: File,
    ): PackagedFb2Result {
        val decoded = decodeFb2Xml(source.rawBytes)
        if (RE_DOCTYPE_OR_ENTITY.containsMatchIn(decoded.xml.take(8192))) {
            throw Fb2ImportException("FB2 XML with DOCTYPE/ENTITY declarations is not allowed.")
        }

        val doc = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                isIgnoringComments = true
                runCatching { isXIncludeAware = false }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
            builder.parse(InputSource(StringReader(decoded.xml)))
        } catch (e: Exception) {
            throw Fb2ImportException("Malformed FB2 XML: ${e.message ?: "parse error"}", e)
        }

        val root = doc.documentElement
            ?: throw Fb2ImportException("Invalid FB2 document: missing root element.")
        if (!localNameOf(root).equals("FictionBook", ignoreCase = true)) {
            throw Fb2ImportException("Not a valid FictionBook (FB2) document (root: <${localNameOf(root)}>).")
        }

        // 1. Decode embedded <binary> images
        val binaries = parseBinaries(root)
        val missingImageRefs = LinkedHashSet<String>()

        // 2. Parse metadata from <description><title-info>
        val descriptionEl = firstChildElement(root, "description")
        val titleInfoEl = descriptionEl?.let { firstChildElement(it, "title-info") }

        val fallbackTitle = stripBookExtension(displayName ?: source.innerEntryName)
            ?.takeIf { it.isNotBlank() } ?: "Без назви"
        val title = titleInfoEl?.let { firstChildElement(it, "book-title") }
            ?.textContent?.let(::collapseWs)?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
        val author = parseAuthors(titleInfoEl).ifBlank { "Невідомий автор" }
        val annotation = titleInfoEl?.let { firstChildElement(it, "annotation") }
            ?.let(::extractPlainText)?.take(600).orEmpty()
        val language = titleInfoEl?.let { firstChildElement(it, "lang") }
            ?.textContent?.trim()?.takeIf { it.isNotBlank() } ?: "uk"

        val coverHref = titleInfoEl?.let { firstChildElement(it, "coverpage") }
            ?.let { firstChildElement(it, "image") }
            ?.let(::extractImageRefId)
            ?.let { refId ->
                val asset = binaries[refId]
                if (asset == null) {
                    missingImageRefs.add(refId)
                    null
                } else {
                    asset.epubHref
                }
            }

        // 3. Separate main <body> and notes/comments <body>
        val bodies = childElements(root, "body")
        if (bodies.isEmpty()) {
            throw Fb2ImportException("FB2 document contains no <body> content.")
        }
        val notesBodies = bodies.filter { body ->
            val n = body.getAttribute("name").trim().lowercase(Locale.ROOT)
            n == "notes" || n == "comments"
        }
        val mainBodies = bodies.filterNot { it in notesBodies }.ifEmpty { listOf(bodies.first()) }

        // Pre-map note target IDs with a dedicated anchor namespace so every
        // <a type="note" l:href="#id"> resolves cleanly to ch_notes.xhtml#<safeId>
        // and records its first referencing chapter/anchor for semantic backlinks.
        val notesChapterHref = if (notesBodies.isNotEmpty()) "ch_notes.xhtml" else null
        val usedNoteAnchors = HashSet<String>()
        val noteAnchorByRawId = LinkedHashMap<String, String>()
        val noteSectionSafeIds = ArrayList<String>()
        var preNoteIdx = 0
        for (nb in notesBodies) {
            val noteSections = childElements(nb, "section")
            for (ns in noteSections) {
                preNoteIdx++
                val rawId = ns.getAttribute("id").trim().ifEmpty { "note-$preNoteIdx" }
                val safeId = uniqueAnchor(rawId, usedNoteAnchors)
                noteSectionSafeIds.add(safeId)
                if (rawId.isNotEmpty() && !noteAnchorByRawId.containsKey(rawId)) {
                    noteAnchorByRawId[rawId] = safeId
                }
            }
            val nestedIds = LinkedHashSet<String>()
            collectSectionIds(nb, nestedIds)
            for (nid in nestedIds) {
                if (!noteAnchorByRawId.containsKey(nid)) {
                    noteAnchorByRawId[nid] = uniqueAnchor(nid, usedNoteAnchors)
                }
            }
        }
        val noteBacklinks = LinkedHashMap<String, String>()
        val usedNoteRefIds = HashSet<String>()
        val noteIds: Set<String> = noteAnchorByRawId.keys

        // 4. Render main chapters and nested TOC tree
        val chapters = mutableListOf<ChapterSpec>()
        val usedAnchors = HashSet<String>()
        var chapterCounter = 0

        for (body in mainBodies) {
            val topSections = childElements(body, "section")
            val preambleNodes = childElements(body).filter { !localNameOf(it).equals("section", ignoreCase = true) }

            if (topSections.isEmpty()) {
                chapterCounter++
                val chHref = "ch%04d.xhtml".format(Locale.ROOT, chapterCounter)
                val chId = "ch%04d".format(Locale.ROOT, chapterCounter)
                val bodyTitle = firstChildElement(body, "title")?.let(::extractTitleText)
                    ?.takeIf { it.isNotBlank() } ?: title
                val tocNode = TocNode(bodyTitle, chHref)
                val html = buildString {
                    renderElementChildren(
                        parent = body,
                        sb = this,
                        depth = 0,
                        chapterHref = chHref,
                        tocParent = tocNode,
                        binaries = binaries,
                        missingImageRefs = missingImageRefs,
                        noteIds = noteIds,
                        notesChapterHref = notesChapterHref,
                        usedAnchors = usedAnchors,
                        sectionPath = "$chapterCounter",
                        noteAnchorByRawId = noteAnchorByRawId,
                        noteBacklinks = noteBacklinks,
                        usedNoteRefIds = usedNoteRefIds,
                    )
                }
                if (html.isNotBlank()) {
                    chapters.add(ChapterSpec(chId, chHref, bodyTitle, html, tocNode))
                }
            } else {
                var pendingPreambleHtml = if (preambleNodes.isNotEmpty()) {
                    buildString {
                        for (node in preambleNodes) {
                            renderBlockElement(
                                el = node,
                                sb = this,
                                depth = 0,
                                chapterHref = "ch%04d.xhtml".format(Locale.ROOT, chapterCounter + 1),
                                tocParent = null,
                                binaries = binaries,
                                missingImageRefs = missingImageRefs,
                                noteIds = noteIds,
                                notesChapterHref = notesChapterHref,
                                usedAnchors = usedAnchors,
                                sectionPath = "0",
                                noteAnchorByRawId = noteAnchorByRawId,
                                noteBacklinks = noteBacklinks,
                                usedNoteRefIds = usedNoteRefIds,
                            )
                        }
                    }
                } else {
                    ""
                }

                for (sec in topSections) {
                    chapterCounter++
                    val chHref = "ch%04d.xhtml".format(Locale.ROOT, chapterCounter)
                    val chId = "ch%04d".format(Locale.ROOT, chapterCounter)
                    val secTitle = firstChildElement(sec, "title")?.let(::extractTitleText)
                        ?.takeIf { it.isNotBlank() } ?: "Розділ $chapterCounter"
                    val tocNode = TocNode(secTitle, chHref)
                    val secHtml = buildString {
                        if (pendingPreambleHtml.isNotBlank()) {
                            append(pendingPreambleHtml)
                            pendingPreambleHtml = ""
                        }
                        renderSection(
                            section = sec,
                            sb = this,
                            depth = 0,
                            chapterHref = chHref,
                            tocParent = tocNode,
                            binaries = binaries,
                            missingImageRefs = missingImageRefs,
                            noteIds = noteIds,
                            notesChapterHref = notesChapterHref,
                            usedAnchors = usedAnchors,
                            sectionPath = "$chapterCounter",
                            isChapterRoot = true,
                            noteAnchorByRawId = noteAnchorByRawId,
                            noteBacklinks = noteBacklinks,
                            usedNoteRefIds = usedNoteRefIds,
                        )
                    }
                    if (secHtml.isNotBlank()) {
                        chapters.add(ChapterSpec(chId, chHref, secTitle, secHtml, tocNode))
                    }
                }
            }
        }

        // 5. Render notes/comments bodies into a dedicated deterministic Notes chapter
        if (notesBodies.isNotEmpty() && notesChapterHref != null) {
            val notesTitle = notesBodies.firstNotNullOfOrNull { firstChildElement(it, "title")?.let(::extractTitleText) }
                ?.takeIf { it.isNotBlank() } ?: "Примітки"
            val notesToc = TocNode(notesTitle, notesChapterHref)
            val notesHtml = buildString {
                append("<h1>").append(xmlEscape(notesTitle)).append("</h1>\n")
                var noteIndex = 0
                for (nb in notesBodies) {
                    val noteSections = childElements(nb, "section")
                    if (noteSections.isEmpty()) {
                        renderElementChildren(
                            parent = nb,
                            sb = this,
                            depth = 1,
                            chapterHref = notesChapterHref,
                            tocParent = notesToc,
                            binaries = binaries,
                            missingImageRefs = missingImageRefs,
                            noteIds = noteIds,
                            notesChapterHref = notesChapterHref,
                            usedAnchors = usedAnchors,
                            sectionPath = "notes",
                        )
                    } else {
                        for (ns in noteSections) {
                            val safeId = noteSectionSafeIds.getOrElse(noteIndex) {
                                val rawId = ns.getAttribute("id").trim().ifEmpty { "note-${noteIndex + 1}" }
                                uniqueAnchor(rawId, usedNoteAnchors)
                            }
                            noteIndex++
                            val backHref = noteBacklinks[safeId]
                            val nTitle = firstChildElement(ns, "title")?.let(::extractTitleText)?.takeIf { it.isNotBlank() }
                            append("""<aside epub:type="footnote" id="${xmlEscape(safeId)}">""")
                            val parts = childElements(ns).filter { !localNameOf(it).equals("title", ignoreCase = true) }
                            if (nTitle != null) {
                                append("""<p class="footnote"><strong>${xmlEscape(nTitle)}</strong>""")
                                if (parts.size == 1 && localNameOf(parts.first()).equals("p", ignoreCase = true)) {
                                    append(" ")
                                    renderInlineChildren(
                                        parts.first(), this, noteIds, notesChapterHref, binaries, missingImageRefs,
                                        chapterHref = notesChapterHref, noteAnchorByRawId = noteAnchorByRawId,
                                        noteBacklinks = noteBacklinks, usedNoteRefIds = usedNoteRefIds,
                                    )
                                    if (backHref != null) {
                                        append(""" <a epub:type="backlink" href="${xmlEscape(backHref)}">↩</a>""")
                                    }
                                    append("</p>")
                                } else {
                                    append("</p>")
                                    var appendedBacklink = false
                                    val lastTextIdx = parts.indexOfLast {
                                        val ln = localNameOf(it).lowercase(Locale.ROOT)
                                        ln == "p" || ln == "subtitle" || ln == "v"
                                    }
                                    for ((idx, p) in parts.withIndex()) {
                                        val trail = if (idx == lastTextIdx) backHref else null
                                        if (trail != null) appendedBacklink = true
                                        renderFootnoteBlock(
                                            p, this, noteIds, notesChapterHref, binaries, missingImageRefs,
                                            trailingBacklinkHref = trail,
                                        )
                                    }
                                    if (backHref != null && !appendedBacklink) {
                                        append("""<p class="footnote"><a epub:type="backlink" href="${xmlEscape(backHref)}">↩</a></p>""")
                                    }
                                }
                            } else {
                                var appendedBacklink = false
                                val lastTextIdx = parts.indexOfLast {
                                    val ln = localNameOf(it).lowercase(Locale.ROOT)
                                    ln == "p" || ln == "subtitle" || ln == "v"
                                }
                                for ((idx, p) in parts.withIndex()) {
                                    val trail = if (idx == lastTextIdx) backHref else null
                                    if (trail != null) appendedBacklink = true
                                    renderFootnoteBlock(
                                        p, this, noteIds, notesChapterHref, binaries, missingImageRefs,
                                        trailingBacklinkHref = trail,
                                    )
                                }
                                if (backHref != null && !appendedBacklink) {
                                    append("""<p class="footnote"><a epub:type="backlink" href="${xmlEscape(backHref)}">↩</a></p>""")
                                }
                            }
                            append("</aside>\n")
                        }
                    }
                }
            }
            if (notesHtml.isNotBlank()) {
                chapters.add(ChapterSpec("ch_notes", notesChapterHref, notesTitle, notesHtml, notesToc))
            }
        }

        if (chapters.isEmpty()) {
            throw Fb2ImportException("FB2 document contains no readable text sections.")
        }

        // 6. Write deterministic EPUB 3 archive + preserved original FB2 source bytes
        writeDeterministicEpub(
            outFile = outFile,
            source = source,
            charsetName = decoded.charsetName,
            displayName = displayName,
            title = title,
            author = author,
            description = annotation,
            language = language,
            coverHref = coverHref,
            chapters = chapters,
            binaries = binaries.values.toList(),
            missingImageRefs = missingImageRefs.toList(),
        )

        return PackagedFb2Result(
            sourceSha256 = source.sourceSha256,
            sourceFormat = source.sourceFormat,
            charsetName = decoded.charsetName,
            title = title,
            author = author,
            language = language,
            chapterCount = chapters.size,
            missingImageRefs = missingImageRefs.toList(),
        )
    }

    private fun parseBinaries(root: Element): Map<String, BinaryAsset> {
        val out = LinkedHashMap<String, BinaryAsset>()
        val mimeDecoder = Base64.getMimeDecoder()
        var totalBytes = 0L
        var index = 0
        for (bin in childElements(root, "binary")) {
            val id = bin.getAttribute("id").trim()
            if (id.isEmpty()) continue
            val rawB64 = bin.textContent ?: continue
            val decoded = try {
                mimeDecoder.decode(rawB64)
            } catch (_: Exception) {
                continue
            }
            if (decoded.isEmpty() || decoded.size > MAX_BINARY_DECODED_BYTES) continue
            if (totalBytes + decoded.size > MAX_TOTAL_BINARY_BYTES) continue
            totalBytes += decoded.size
            index++
            val contentType = bin.getAttribute("content-type").trim().lowercase(Locale.ROOT)
                .ifEmpty { guessMediaTypeFromId(id) }
            val ext = extensionForMediaType(contentType, id)
            val href = "images/img_%04d.%s".format(Locale.ROOT, index, ext)
            out[id] = BinaryAsset(id = id, mediaType = contentType, epubHref = href, bytes = decoded)
        }
        return out
    }

    private fun parseAuthors(titleInfo: Element?): String {
        if (titleInfo == null) return ""
        val authors = childElements(titleInfo, "author").mapNotNull { authorEl ->
            val first = firstChildElement(authorEl, "first-name")?.textContent?.let(::collapseWs).orEmpty()
            val middle = firstChildElement(authorEl, "middle-name")?.textContent?.let(::collapseWs).orEmpty()
            val last = firstChildElement(authorEl, "last-name")?.textContent?.let(::collapseWs).orEmpty()
            val full = listOf(first, middle, last).filter { it.isNotBlank() }.joinToString(" ")
            full.ifBlank {
                firstChildElement(authorEl, "nickname")?.textContent?.let(::collapseWs).orEmpty()
            }.takeIf { it.isNotBlank() }
        }
        return authors.joinToString(", ")
    }

    private fun collectSectionIds(el: Element, out: MutableSet<String>) {
        val id = el.getAttribute("id").trim()
        if (id.isNotEmpty()) out.add(id)
        for (child in childElements(el)) {
            collectSectionIds(child, out)
        }
    }

    private fun renderSection(
        section: Element,
        sb: StringBuilder,
        depth: Int,
        chapterHref: String,
        tocParent: TocNode?,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
        noteIds: Set<String>,
        notesChapterHref: String?,
        usedAnchors: MutableSet<String>,
        sectionPath: String,
        isChapterRoot: Boolean,
        noteAnchorByRawId: Map<String, String> = emptyMap(),
        noteBacklinks: MutableMap<String, String> = LinkedHashMap(),
        usedNoteRefIds: MutableSet<String> = HashSet(),
    ) {
        val rawId = section.getAttribute("id").trim()
        val anchorId = if (rawId.isNotEmpty()) {
            uniqueAnchor(rawId, usedAnchors)
        } else {
            uniqueAnchor("fb2-sec-$sectionPath", usedAnchors)
        }

        val titleEl = firstChildElement(section, "title")
        val secTitle = titleEl?.let(::extractTitleText)?.takeIf { it.isNotBlank() }

        val nextTocParent: TocNode? = if (isChapterRoot) {
            tocParent
        } else if (secTitle != null && tocParent != null) {
            val childNode = TocNode(secTitle, "$chapterHref#$anchorId")
            tocParent.children.add(childNode)
            childNode
        } else {
            tocParent
        }

        val headingTag = when {
            depth <= 0 -> "h1"
            depth == 1 -> "h2"
            else -> "h3"
        }
        if (secTitle != null) {
            sb.append('<').append(headingTag).append(""" id="${xmlEscape(anchorId)}">""")
                .append(xmlEscape(secTitle))
                .append("</").append(headingTag).append(">\n")
        }

        var subIdx = 0
        for (child in childElements(section)) {
            val tag = localNameOf(child).lowercase(Locale.ROOT)
            if (tag == "title") continue
            if (tag == "section") {
                subIdx++
                renderSection(
                    section = child,
                    sb = sb,
                    depth = depth + 1,
                    chapterHref = chapterHref,
                    tocParent = nextTocParent,
                    binaries = binaries,
                    missingImageRefs = missingImageRefs,
                    noteIds = noteIds,
                    notesChapterHref = notesChapterHref,
                    usedAnchors = usedAnchors,
                    sectionPath = "$sectionPath-$subIdx",
                    isChapterRoot = false,
                )
            } else {
                renderBlockElement(
                    el = child,
                    sb = sb,
                    depth = depth,
                    chapterHref = chapterHref,
                    tocParent = nextTocParent,
                    binaries = binaries,
                    missingImageRefs = missingImageRefs,
                    noteIds = noteIds,
                    notesChapterHref = notesChapterHref,
                    usedAnchors = usedAnchors,
                    sectionPath = sectionPath,
                    noteAnchorByRawId = noteAnchorByRawId,
                    noteBacklinks = noteBacklinks,
                    usedNoteRefIds = usedNoteRefIds,
                )
            }
        }
    }

    private fun renderElementChildren(
        parent: Element,
        sb: StringBuilder,
        depth: Int,
        chapterHref: String,
        tocParent: TocNode?,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
        noteIds: Set<String>,
        notesChapterHref: String?,
        usedAnchors: MutableSet<String>,
        sectionPath: String,
        noteAnchorByRawId: Map<String, String> = emptyMap(),
        noteBacklinks: MutableMap<String, String> = LinkedHashMap(),
        usedNoteRefIds: MutableSet<String> = HashSet(),
    ) {
        for (child in childElements(parent)) {
            renderBlockElement(
                el = child,
                sb = sb,
                depth = depth,
                chapterHref = chapterHref,
                tocParent = tocParent,
                binaries = binaries,
                missingImageRefs = missingImageRefs,
                noteIds = noteIds,
                notesChapterHref = notesChapterHref,
                usedAnchors = usedAnchors,
                sectionPath = sectionPath,
            )
        }
    }

    private fun renderBlockElement(
        el: Element,
        sb: StringBuilder,
        depth: Int,
        chapterHref: String,
        tocParent: TocNode?,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
        noteIds: Set<String>,
        notesChapterHref: String?,
        usedAnchors: MutableSet<String>,
        sectionPath: String,
        noteAnchorByRawId: Map<String, String> = emptyMap(),
        noteBacklinks: MutableMap<String, String> = LinkedHashMap(),
        usedNoteRefIds: MutableSet<String> = HashSet(),
    ) {
        val idAttr = el.getAttribute("id").trim().takeIf { it.isNotEmpty() }
            ?.let { """ id="${xmlEscape(uniqueAnchor(it, usedAnchors))}"""" }.orEmpty()
        when (localNameOf(el).lowercase(Locale.ROOT)) {
            "title" -> {
                val txt = extractTitleText(el)
                if (txt.isNotBlank()) {
                    val h = if (depth <= 0) "h1" else if (depth == 1) "h2" else "h3"
                    sb.append("<$h$idAttr>${xmlEscape(txt)}</$h>\n")
                }
            }
            "subtitle" -> {
                sb.append("<h3$idAttr>")
                renderInlineChildren(el, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                sb.append("</h3>\n")
            }
            "p" -> {
                sb.append("<p$idAttr>")
                renderInlineChildren(el, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                sb.append("</p>\n")
            }
            "empty-line" -> {
                sb.append("<hr/>\n")
            }
            "epigraph", "cite" -> {
                sb.append("<blockquote$idAttr>\n")
                for (child in childElements(el)) {
                    val childTag = localNameOf(child).lowercase(Locale.ROOT)
                    if (childTag == "text-author") {
                        sb.append("<p><em>")
                        renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                        sb.append("</em></p>\n")
                    } else {
                        renderBlockElement(
                            child, sb, depth + 1, chapterHref, tocParent,
                            binaries, missingImageRefs, noteIds, notesChapterHref, usedAnchors, sectionPath, noteAnchorByRawId, noteBacklinks, usedNoteRefIds,
                        )
                    }
                }
                sb.append("</blockquote>\n")
            }
            "poem" -> {
                sb.append("<blockquote$idAttr>\n")
                for (child in childElements(el)) {
                    when (localNameOf(child).lowercase(Locale.ROOT)) {
                        "title" -> {
                            val txt = extractTitleText(child)
                            if (txt.isNotBlank()) sb.append("<p><strong>${xmlEscape(txt)}</strong></p>\n")
                        }
                        "stanza" -> {
                            val lines = childElements(child, "v")
                            if (lines.isNotEmpty()) {
                                sb.append("<p>")
                                lines.forEachIndexed { idx, vEl ->
                                    if (idx > 0) sb.append("<br/>")
                                    renderInlineChildren(vEl, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                                }
                                sb.append("</p>\n")
                            }
                        }
                        "text-author", "date" -> {
                            sb.append("<p><em>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</em></p>\n")
                        }
                        else -> renderBlockElement(
                            child, sb, depth + 1, chapterHref, tocParent,
                            binaries, missingImageRefs, noteIds, notesChapterHref, usedAnchors, sectionPath, noteAnchorByRawId, noteBacklinks, usedNoteRefIds,
                        )
                    }
                }
                sb.append("</blockquote>\n")
            }
            "image" -> {
                renderImageBlock(el, sb, binaries, missingImageRefs)
            }
            "table" -> {
                sb.append("<table$idAttr>\n")
                for (tr in childElements(el, "tr")) {
                    sb.append("<tr>")
                    for (cell in childElements(tr)) {
                        val ct = localNameOf(cell).lowercase(Locale.ROOT)
                        if (ct == "th" || ct == "td") {
                            sb.append("<$ct>")
                            renderInlineChildren(cell, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</$ct>")
                        }
                    }
                    sb.append("</tr>\n")
                }
                sb.append("</table>\n")
            }
            "annotation" -> {
                sb.append("<blockquote$idAttr>\n")
                renderElementChildren(
                    el, sb, depth + 1, chapterHref, tocParent,
                    binaries, missingImageRefs, noteIds, notesChapterHref, usedAnchors, sectionPath, noteAnchorByRawId, noteBacklinks, usedNoteRefIds,
                )
                sb.append("</blockquote>\n")
            }
            else -> {
                val txt = extractPlainText(el)
                if (txt.isNotBlank()) {
                    sb.append("<p$idAttr>${xmlEscape(txt)}</p>\n")
                }
            }
        }
    }

    private fun renderFootnoteBlock(
        el: Element,
        sb: StringBuilder,
        noteIds: Set<String>,
        notesChapterHref: String?,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
        trailingBacklinkHref: String? = null,
    ) {
        when (localNameOf(el).lowercase(Locale.ROOT)) {
            "p", "subtitle", "v" -> {
                sb.append("""<p class="footnote">""")
                renderInlineChildren(el, sb, noteIds, notesChapterHref, binaries, missingImageRefs)
                if (trailingBacklinkHref != null) {
                    sb.append(""" <a epub:type="backlink" href="${xmlEscape(trailingBacklinkHref)}">↩</a>""")
                }
                sb.append("</p>")
            }
            "image" -> renderImageBlock(el, sb, binaries, missingImageRefs)
            else -> {
                val txt = extractPlainText(el)
                if (txt.isNotBlank()) sb.append("""<p class="footnote">${xmlEscape(txt)}</p>""")
            }
        }
    }

    private fun renderImageBlock(
        el: Element,
        sb: StringBuilder,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
    ) {
        val refId = extractImageRefId(el) ?: return
        val alt = el.getAttribute("alt").trim()
        val caption = el.getAttribute("title").trim()
        val asset = binaries[refId]
        if (asset == null) {
            missingImageRefs.add(refId)
            val label = alt.ifBlank { caption.ifBlank { refId } }
            sb.append("""<p class="fb2-missing-image">[Ілюстрація недоступна: ${xmlEscape(label)}]</p>""").append('\n')
            return
        }
        sb.append("<figure>")
        sb.append("""<img src="${xmlEscape(asset.epubHref)}" alt="${xmlEscape(alt.ifBlank { caption })}"/>""")
        if (caption.isNotBlank()) {
            sb.append("<figcaption>${xmlEscape(caption)}</figcaption>")
        }
        sb.append("</figure>\n")
    }

    private fun renderInlineChildren(
        el: Element,
        sb: StringBuilder,
        noteIds: Set<String>,
        notesChapterHref: String?,
        binaries: Map<String, BinaryAsset>,
        missingImageRefs: MutableSet<String>,
        chapterHref: String? = null,
        noteAnchorByRawId: Map<String, String> = emptyMap(),
        noteBacklinks: MutableMap<String, String> = LinkedHashMap(),
        usedNoteRefIds: MutableSet<String> = HashSet(),
    ) {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            when (node.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    sb.append(xmlEscape(node.nodeValue.orEmpty()))
                }
                Node.ELEMENT_NODE -> {
                    val child = node as Element
                    when (localNameOf(child).lowercase(Locale.ROOT)) {
                        "strong" -> {
                            sb.append("<strong>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</strong>")
                        }
                        "emphasis" -> {
                            sb.append("<em>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</em>")
                        }
                        "strikethrough" -> {
                            sb.append("<s>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</s>")
                        }
                        "code" -> {
                            sb.append("<code>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</code>")
                        }
                        "sup" -> {
                            sb.append("<sup>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</sup>")
                        }
                        "sub" -> {
                            sb.append("<sub>")
                            renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            sb.append("</sub>")
                        }
                        "a" -> {
                            val rawHref = extractHrefAttr(child).orEmpty()
                            val isNote = child.getAttribute("type").equals("note", ignoreCase = true)
                            val targetId = rawHref.removePrefix("#").trim()
                            if (isNote && notesChapterHref != null && targetId in noteIds) {
                                val safeNoteId = noteAnchorByRawId[targetId] ?: targetId
                                val refIdAttr = if (chapterHref != null && chapterHref != notesChapterHref) {
                                    val refId = uniqueAnchor("noteref-$safeNoteId", usedNoteRefIds)
                                    if (!noteBacklinks.containsKey(safeNoteId)) {
                                        noteBacklinks[safeNoteId] = "$chapterHref#$refId"
                                    }
                                    " id=\"${xmlEscape(refId)}\""
                                } else {
                                    ""
                                }
                                sb.append("""<a$refIdAttr epub:type="noteref" href="${xmlEscape("$notesChapterHref#$safeNoteId")}"><sup>""")
                                renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                                sb.append("</sup></a>")
                            } else if (rawHref.isNotBlank()) {
                                sb.append("""<a href="${xmlEscape(rawHref)}">""")
                                renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                                sb.append("</a>")
                            } else {
                                renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                            }
                        }
                        "image" -> {
                            val refId = extractImageRefId(child)
                            if (refId != null && refId !in binaries) {
                                missingImageRefs.add(refId)
                            }
                        }
                        else -> renderInlineChildren(child, sb, noteIds, notesChapterHref, binaries, missingImageRefs, chapterHref, noteAnchorByRawId, noteBacklinks, usedNoteRefIds)
                    }
                }
            }
        }
    }

    private fun writeDeterministicEpub(
        outFile: File,
        source: ExtractedFb2Source,
        charsetName: String,
        displayName: String?,
        title: String,
        author: String,
        description: String,
        language: String,
        coverHref: String?,
        chapters: List<ChapterSpec>,
        binaries: List<BinaryAsset>,
        missingImageRefs: List<String>,
    ) {
        val escapedTitle = xmlEscape(title)
        val escapedAuthor = xmlEscape(author)
        val escapedLang = xmlEscape(language)
        val descTag = if (description.isNotBlank()) {
            "\n    <dc:description>${xmlEscape(description)}</dc:description>"
        } else {
            ""
        }

        val manifestXml = buildString {
            append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            for (ch in chapters) {
                append("""    <item id="${xmlEscape(ch.id)}" href="${xmlEscape(ch.href)}" media-type="application/xhtml+xml"/>""").append('\n')
            }
            binaries.forEachIndexed { idx, bin ->
                val props = if (bin.epubHref == coverHref) """ properties="cover-image"""" else ""
                append("""    <item id="img_$idx" href="${xmlEscape(bin.epubHref)}" media-type="${xmlEscape(bin.mediaType)}"$props/>""").append('\n')
            }
        }

        val spineXml = buildString {
            for (ch in chapters) {
                append("""    <itemref idref="${xmlEscape(ch.id)}"/>""").append('\n')
            }
        }

        val opfXml = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:holos:fb2:${source.sourceSha256}</dc:identifier>
    <dc:title>$escapedTitle</dc:title>
    <dc:creator>$escapedAuthor</dc:creator>
    <dc:language>$escapedLang</dc:language>$descTag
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
            for (ch in chapters) {
                writeTocNode(ch.tocNode, this)
            }
            append("""</ol></nav></body></html>""")
        }

        val sourceMetaJson = buildString {
            append('{')
            append(""""sourceFormat":${jsonString(source.sourceFormat)},""")
            append(""""sourceSha256":${jsonString(source.sourceSha256)},""")
            append(""""charset":${jsonString(charsetName)},""")
            append(""""originalFileName":${jsonString(displayName ?: source.innerEntryName ?: "")},""")
            append(""""missingImageRefs":[""")
            missingImageRefs.forEachIndexed { i, ref ->
                if (i > 0) append(',')
                append(jsonString(ref))
            }
            append("]}")
        }

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            fun putBytes(name: String, bytes: ByteArray) {
                val entry = ZipEntry(name).apply { time = 0L }
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
            fun putText(name: String, text: String) = putBytes(name, text.toByteArray(Charsets.UTF_8))

            // 1. Uncompressed STORED mimetype first (valid EPUB 3)
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                time = 0L
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            // 2. Container + preserved original FB2 source bytes
            putText(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            putBytes(SOURCE_ENTRY_PATH, source.rawBytes)
            putText(SOURCE_META_ENTRY_PATH, sourceMetaJson)

            // 3. OPF + nested Nav TOC
            putText("OEBPS/package.opf", opfXml)
            putText("OEBPS/nav.xhtml", navXml)

            // 4. Deterministic XHTML chapters
            for (ch in chapters) {
                val xhtml = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>${xmlEscape(ch.title)}</title></head>
<body>
${ch.bodyHtml}</body>
</html>"""
                putText("OEBPS/${ch.href}", xhtml)
            }

            // 5. Embedded images
            for (bin in binaries) {
                putBytes("OEBPS/${bin.epubHref}", bin.bytes)
            }
        }
    }

    private fun writeTocNode(node: TocNode, sb: StringBuilder) {
        sb.append("""<li><a href="${xmlEscape(node.href)}">${xmlEscape(node.title)}</a>""")
        if (node.children.isNotEmpty()) {
            sb.append("<ol>")
            for (child in node.children) {
                writeTocNode(child, sb)
            }
            sb.append("</ol>")
        }
        sb.append("</li>\n")
    }

    private fun readBoundedEntry(zip: ZipFile, entry: ZipEntry, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 14)
        var total = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) {
                    throw Fb2ImportException(
                        "FB2 file inside ZIP archive exceeds the ${maxBytes / (1024 * 1024)} MB limit.",
                    )
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun extractImageRefId(el: Element): String? =
        extractHrefAttr(el)?.trim()?.removePrefix("#")?.takeIf { it.isNotBlank() }

    private fun extractHrefAttr(el: Element): String? {
        val attrs = el.attributes ?: return null
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val name = attr.localName ?: attr.nodeName.substringAfter(':')
            if (name.equals("href", ignoreCase = true)) {
                val v = attr.nodeValue?.trim()
                if (!v.isNullOrBlank()) return v
            }
        }
        return null
    }

    private fun extractTitleText(titleEl: Element): String {
        val ps = childElements(titleEl, "p")
        if (ps.isNotEmpty()) {
            return ps.mapNotNull { extractPlainText(it).takeIf { t -> t.isNotBlank() } }.joinToString(" — ")
        }
        return extractPlainText(titleEl)
    }

    private fun extractPlainText(node: Node): String = collapseWs(node.textContent.orEmpty())

    private fun collapseWs(s: String): String = RE_WS.replace(s, " ").trim()

    private fun localNameOf(el: Element): String = el.localName ?: el.tagName.substringAfter(':')

    private fun childElements(parent: Element, localName: String? = null): List<Element> {
        val out = mutableListOf<Element>()
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val el = n as Element
                if (localName == null || localNameOf(el).equals(localName, ignoreCase = true)) {
                    out.add(el)
                }
            }
        }
        return out
    }

    private fun firstChildElement(parent: Element, localName: String): Element? =
        childElements(parent, localName).firstOrNull()

    private fun uniqueAnchor(raw: String, used: MutableSet<String>): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_.:-]"), "_").ifEmpty { "sec" }
        if (used.add(cleaned)) return cleaned
        var suffix = 2
        while (true) {
            val candidate = "${cleaned}_$suffix"
            if (used.add(candidate)) return candidate
            suffix++
        }
    }

    private fun guessMediaTypeFromId(id: String): String = when (id.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        else -> "image/jpeg"
    }

    private fun extensionForMediaType(mediaType: String, id: String): String = when {
        mediaType.contains("png") -> "png"
        mediaType.contains("webp") -> "webp"
        mediaType.contains("gif") -> "gif"
        mediaType.contains("svg") -> "svg"
        mediaType.contains("jpeg") || mediaType.contains("jpg") -> "jpg"
        else -> id.substringAfterLast('.', "jpg").lowercase(Locale.ROOT)
            .takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif") } ?: "jpg"
    }

    private fun stripBookExtension(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return when {
            base.endsWith(".fb2.zip", ignoreCase = true) -> base.dropLast(8)
            base.endsWith(".fb2", ignoreCase = true) -> base.dropLast(4)
            base.endsWith(".epub", ignoreCase = true) -> base.dropLast(5)
            base.endsWith(".zip", ignoreCase = true) -> base.dropLast(4)
            else -> base
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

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
