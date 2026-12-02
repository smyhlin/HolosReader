package com.holos.reader.epub

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Central import format registry for local book files (#208).
 *
 * Keeps EPUB handling untouched while routing `.fb2` and single-book `.fb2.zip` inputs
 * through [Fb2Importer] with bounded archive inspection and stable source-content identity.
 */
object BookImportRegistry {

    enum class Format {
        EPUB,
        FB2,
        FB2_ZIP,
        TXT,
        CBZ,
        MARKDOWN,
        HTML,
        RTF,
        M4B,
        MP3,
        AUDIOBOOK_ZIP,
    }

    data class PreparedImport(
        val format: Format,
        val epubFile: File,
        val contentSha256: String,
        val displayTitleFallback: String?,
        val ownsEpubFile: Boolean,
        val sourceSha256: String = contentSha256,
        val sourceCharset: String? = null,
    )

    val PICKER_MIME_TYPES: Array<String> = arrayOf(
        "application/epub+zip",
        "application/x-epub+zip",
        "application/x-fictionbook+xml",
        "application/fb2+xml",
        "text/plain",
        "text/markdown",
        "text/x-markdown",
        "text/html",
        "application/xhtml+xml",
        "application/rtf",
        "text/rtf",
        "text/richtext",
        "text/xml",
        "application/xml",
        "application/vnd.comicbook+zip",
        "application/x-cbz",
        "application/zip",
        "application/x-zip-compressed",
        "audio/mp4",
        "audio/x-m4b",
        "audio/m4b",
        "audio/mpeg",
        "audio/mp3",
        "application/audiobook+zip",
        "application/lpf+zip",
        "application/octet-stream",
    )

    /**
     * Used during recursive folder import (`ACTION_OPEN_DOCUMENT_TREE`) so we import
     * `.epub`, `.fb2`, `.fb2.zip`, `.txt`, and `.text` files without tripping over unrelated `.zip` archives.
     */
    fun isSupportedFolderImportFile(displayName: String, mimeType: String?): Boolean {
        val lower = displayName.lowercase(Locale.ROOT)
        if (
            lower.endsWith(".epub") ||
            lower.endsWith(".fb2") ||
            lower.endsWith(".fb2.zip") ||
            lower.endsWith(".txt") ||
            lower.endsWith(".text") ||
            lower.endsWith(".cbz") ||
            lower.endsWith(".md") ||
            lower.endsWith(".markdown") ||
            lower.endsWith(".html") ||
            lower.endsWith(".htm") ||
            lower.endsWith(".xhtml") ||
            lower.endsWith(".rtf") ||
            lower.endsWith(".m4b") ||
            lower.endsWith(".m4a") ||
            lower.endsWith(".mp3") ||
            lower.endsWith(".audiobook") ||
            lower.endsWith(".lpf")
        ) {
            return true
        }
        val mime = normalizeMime(mimeType)
        return mime == "application/epub+zip" ||
            mime == "application/x-epub+zip" ||
            mime == "application/x-fictionbook+xml" ||
            mime == "application/fb2+xml" ||
            mime == "text/plain" ||
            mime == "application/vnd.comicbook+zip" ||
            mime == "application/x-cbz" ||
            mime == "text/markdown" ||
            mime == "text/x-markdown" ||
            mime == "text/html" ||
            mime == "application/xhtml+xml" ||
            mime == "application/rtf" ||
            mime == "text/rtf" ||
            mime == "text/richtext" ||
            mime == "audio/mp4" ||
            mime == "audio/x-m4b" ||
            mime == "audio/m4b" ||
            mime == "audio/mpeg" ||
            mime == "audio/mp3" ||
            mime == "application/audiobook+zip" ||
            mime == "application/lpf+zip"
    }

    fun stripKnownExtension(displayName: String?): String? {
        if (displayName.isNullOrBlank()) return null
        val lower = displayName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".fb2.zip") -> displayName.dropLast(8)
            lower.endsWith(".fb2") -> displayName.dropLast(4)
            lower.endsWith(".epub") -> displayName.dropLast(5)
            lower.endsWith(".text") -> displayName.dropLast(5)
            lower.endsWith(".txt") -> displayName.dropLast(4)
            lower.endsWith(".cbz") -> displayName.dropLast(4)
            lower.endsWith(".markdown") -> displayName.dropLast(9)
            lower.endsWith(".md") -> displayName.dropLast(3)
            lower.endsWith(".xhtml") -> displayName.dropLast(6)
            lower.endsWith(".html") -> displayName.dropLast(5)
            lower.endsWith(".htm") -> displayName.dropLast(4)
            lower.endsWith(".rtf") -> displayName.dropLast(4)
            lower.endsWith(".m4b") -> displayName.dropLast(4)
            lower.endsWith(".m4a") -> displayName.dropLast(4)
            lower.endsWith(".mp3") -> displayName.dropLast(4)
            lower.endsWith(".audiobook") -> displayName.dropLast(10)
            lower.endsWith(".lpf") -> displayName.dropLast(4)
            lower.endsWith(".zip") -> displayName.dropLast(4)
            else -> displayName
        }
    }

    fun isTextImportCandidate(
        file: File,
        displayName: String?,
        mimeType: String? = null,
    ): Boolean = try {
        detectFormat(file, displayName, mimeType) == Format.TXT
    } catch (_: Exception) {
        false
    }

    /**
     * Inspects a staged local file (by magic bytes + container structure + filename) and
     * prepares an indexable EPUB file alongside its stable `contentSha256`.
     *
     * - For EPUB files: returns `stagedRawFile` untouched with `rawSha256` (zero EPUB regression).
     * - For FB2 / single-book FB2.ZIP: extracts raw FB2 bytes, packages deterministically to
     *   `packagedEpubTarget`, preserves unmodified FB2 source bytes inside `META-INF/holos-source.fb2`,
     *   and returns `sourceSha256` (SHA-256 of raw FB2 bytes) so `.fb2` and `.fb2.zip` share identity.
     */
    fun prepareStagedFile(
        stagedRawFile: File,
        rawSha256: String,
        displayName: String?,
        packagedEpubTarget: File,
        mimeType: String? = null,
        charsetOverride: String? = null,
        htmlResourceResolver: HtmlResourceResolver = HtmlResourceResolver.NONE,
        htmlOptions: HtmlImporter.HtmlImportOptions = HtmlImporter.HtmlImportOptions(),
    ): PreparedImport {
        val format = detectFormat(stagedRawFile, displayName, mimeType)
        return when (format) {
            Format.EPUB -> PreparedImport(
                format = Format.EPUB,
                epubFile = stagedRawFile,
                contentSha256 = rawSha256,
                displayTitleFallback = stripKnownExtension(displayName),
                ownsEpubFile = false,
                sourceSha256 = rawSha256,
            )
            Format.FB2 -> {
                val source = Fb2Importer.readRawFb2File(stagedRawFile)
                val packaged = Fb2Importer.packageToEpub(source, displayName, packagedEpubTarget)
                PreparedImport(
                    format = Format.FB2,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                )
            }
            Format.FB2_ZIP -> {
                val source = Fb2Importer.extractSingleFb2FromZip(stagedRawFile)
                val packaged = Fb2Importer.packageToEpub(source, displayName, packagedEpubTarget)
                PreparedImport(
                    format = Format.FB2_ZIP,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                )
            }
            Format.TXT -> {
                val source = TxtImporter.readRawTxtFile(stagedRawFile)
                val packaged = TxtImporter.packageToEpub(
                    source = source,
                    displayName = displayName,
                    outFile = packagedEpubTarget,
                    charsetOverride = charsetOverride,
                )
                PreparedImport(
                    format = Format.TXT,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.derivedSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                    sourceCharset = packaged.charsetName,
                )
            }
            Format.MARKDOWN -> {
                val source = MarkdownImporter.readRawMarkdownFile(stagedRawFile)
                val packaged = MarkdownImporter.packageToEpub(source, displayName, packagedEpubTarget)
                PreparedImport(
                    format = Format.MARKDOWN,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                )
            }
            Format.HTML -> {
                val source = HtmlImporter.readRawHtmlFile(stagedRawFile)
                val packaged = HtmlImporter.packageToEpub(
                    source = source,
                    displayName = displayName,
                    outputEpubFile = packagedEpubTarget,
                    resourceResolver = htmlResourceResolver,
                    options = htmlOptions,
                )
                PreparedImport(
                    format = Format.HTML,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.bundleSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                )
            }
            Format.RTF -> {
                val source = RtfImporter.readRawRtfFile(stagedRawFile)
                val packaged = RtfImporter.packageToEpub(source, displayName, packagedEpubTarget)
                PreparedImport(
                    format = Format.RTF,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = stripKnownExtension(displayName),
                    ownsEpubFile = true,
                )
            }
            Format.CBZ -> {
                val packaged = CbzComicImporter.packageCbzToEpub(stagedRawFile, displayName, packagedEpubTarget)
                PreparedImport(
                    format = Format.CBZ,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = packaged.title,
                    ownsEpubFile = true,
                )
            }
            Format.M4B -> {
                val packaged = com.holos.reader.audiobook.LocalAudiobookImporter.packageM4bToEpub(
                    sourceFile = stagedRawFile,
                    sourceSha256 = rawSha256,
                    displayName = displayName,
                    outputEpubFile = packagedEpubTarget,
                )
                PreparedImport(
                    format = Format.M4B,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = packaged.manifest.title,
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                )
            }
            Format.MP3 -> {
                val packaged = com.holos.reader.audiobook.LocalAudiobookImporter.packageMp3ToEpub(
                    sourceFile = stagedRawFile,
                    sourceSha256 = rawSha256,
                    displayName = displayName,
                    outputEpubFile = packagedEpubTarget,
                )
                PreparedImport(
                    format = Format.MP3,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = packaged.manifest.title,
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                )
            }
            Format.AUDIOBOOK_ZIP -> {
                val packaged = com.holos.reader.audiobook.LocalAudiobookImporter.packageZipAudiobookToEpub(
                    sourceZipFile = stagedRawFile,
                    sourceSha256 = rawSha256,
                    displayName = displayName,
                    outputEpubFile = packagedEpubTarget,
                )
                PreparedImport(
                    format = Format.AUDIOBOOK_ZIP,
                    epubFile = packagedEpubTarget,
                    contentSha256 = packaged.sourceSha256,
                    displayTitleFallback = packaged.manifest.title,
                    ownsEpubFile = true,
                    sourceSha256 = packaged.sourceSha256,
                )
            }
        }
    }

    fun detectFormat(file: File, displayName: String?, mimeType: String? = null): Format {
        val header = readHeaderBytes(file, 512)
        val isZip = header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (
                (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                    (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                    (header[2] == 0x07.toByte() && header[3] == 0x08.toByte())
                )

        if (isZip) {
            if (looksLikeEpubZip(file)) return Format.EPUB
            val lowerName = displayName?.lowercase(Locale.ROOT).orEmpty()
            if (lowerName.endsWith(".epub")) return Format.EPUB
            if (lowerName.endsWith(".cbz") || CbzComicImporter.looksLikeCbzZip(file)) {
                return Format.CBZ
            }
            if (lowerName.endsWith(".audiobook") || lowerName.endsWith(".lpf") ||
                com.holos.reader.audiobook.LocalAudiobookImporter.looksLikeAudiobookZip(file)
            ) {
                return Format.AUDIOBOOK_ZIP
            }
            // Non-EPUB ZIP archive -> route to bounded FB2.ZIP inspector
            return Format.FB2_ZIP
        }

        if (com.holos.reader.audiobook.LocalAudiobookImporter.looksLikeMp4Audio(header)) return Format.M4B
        if (com.holos.reader.audiobook.Mp3Id3Metadata.looksLikeMp3(header)) return Format.MP3
        val audioExtLower = displayName?.lowercase(Locale.ROOT).orEmpty()
        if (audioExtLower.endsWith(".m4b") || audioExtLower.endsWith(".m4a")) return Format.M4B
        if (audioExtLower.endsWith(".mp3")) return Format.MP3
        if (looksLikeFb2Xml(header)) return Format.FB2
        val lowerName = displayName?.lowercase(Locale.ROOT).orEmpty()
        if (lowerName.endsWith(".rtf")) return Format.RTF
        if (RtfImporter.looksLikeRtfHeader(header)) return Format.RTF
        if (lowerName.endsWith(".fb2")) return Format.FB2
        if (lowerName.endsWith(".md") || lowerName.endsWith(".markdown") || lowerName.endsWith(".mdown") || lowerName.endsWith(".mkd")) {
            return Format.MARKDOWN
        }
        if (lowerName.endsWith(".html") || lowerName.endsWith(".htm") || lowerName.endsWith(".xhtml")) return Format.HTML
        if (lowerName.endsWith(".txt") || lowerName.endsWith(".text")) return Format.TXT
        if (lowerName.endsWith(".cbz")) {
            throw CbzImportException("File is not a valid CBZ/ZIP archive.")
        }
        if (looksLikeHtmlDocument(header)) return Format.HTML
        if (lowerName.endsWith(".fb2.zip") || lowerName.endsWith(".zip")) {
            throw Fb2ImportException("File is not a valid ZIP archive.")
        }
        if (normalizeMime(mimeType) == "text/plain") return Format.TXT
        return Format.EPUB
    }

    private fun normalizeMime(mimeType: String?): String =
        mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun looksLikeEpubZip(file: File): Boolean = try {
        ZipFile(file).use { zip ->
            zip.getEntry("META-INF/container.xml") != null ||
                zip.getEntry("mimetype")?.let { entry ->
                    zip.getInputStream(entry).use { input ->
                        val buf = ByteArray(64)
                        val n = input.read(buf)
                        n > 0 && String(buf, 0, n, Charsets.US_ASCII).trim() == "application/epub+zip"
                    }
                } == true
        }
    } catch (_: Exception) {
        false
    }

    private fun looksLikeFb2Xml(header: ByteArray): Boolean {
        if (header.isEmpty()) return false
        val probe = when {
            header.size >= 2 && header[0] == 0xFF.toByte() && header[1] == 0xFE.toByte() ->
                String(header, 2, header.size - 2, Charsets.UTF_16LE)
            header.size >= 2 && header[0] == 0xFE.toByte() && header[1] == 0xFF.toByte() ->
                String(header, 2, header.size - 2, Charsets.UTF_16BE)
            header.size >= 3 && header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte() ->
                String(header, 3, header.size - 3, Charsets.UTF_8)
            else -> String(header, Charsets.ISO_8859_1)
        }
        return probe.contains("<FictionBook", ignoreCase = true) ||
            probe.contains("gribuser.ru/xml/fictionbook", ignoreCase = true)
    }

    private fun looksLikeHtmlDocument(header: ByteArray): Boolean {
        if (header.isEmpty()) return false
        val probe = when {
            header.size >= 2 && header[0] == 0xFF.toByte() && header[1] == 0xFE.toByte() ->
                String(header, 2, header.size - 2, Charsets.UTF_16LE)
            header.size >= 2 && header[0] == 0xFE.toByte() && header[1] == 0xFF.toByte() ->
                String(header, 2, header.size - 2, Charsets.UTF_16BE)
            header.size >= 3 && header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte() ->
                String(header, 3, header.size - 3, Charsets.UTF_8)
            else -> String(header, Charsets.ISO_8859_1)
        }.trimStart()
        return probe.contains("<!DOCTYPE html", ignoreCase = true) ||
            probe.contains("<html", ignoreCase = true) ||
            (probe.contains("<head", ignoreCase = true) && probe.contains("<body", ignoreCase = true))
    }

    private fun readHeaderBytes(file: File, maxLen: Int): ByteArray {
        val len = minOf(file.length(), maxLen.toLong()).toInt().coerceAtLeast(0)
        if (len == 0) return ByteArray(0)
        val out = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(out)
        }
        return out
    }
}
