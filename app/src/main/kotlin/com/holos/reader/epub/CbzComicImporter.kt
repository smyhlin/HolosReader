package com.holos.reader.epub

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class CbzImportException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class ComicPageDirection { LTR, RTL }

enum class ComicSpreadMode { SINGLE_PORTRAIT, TWO_PAGE_SPREAD }

data class ComicPageMeta(
    val index: Int,
    val sourceName: String,
    val isCover: Boolean = false,
    val isDoublePage: Boolean = false,
    val accessibleDescription: String = "",
)

data class ComicSpread(
    val leftPage: ComicPageMeta?,
    val rightPage: ComicPageMeta?,
    val readingOrderPages: List<ComicPageMeta>,
)

data class ComicInfoMetadata(
    val title: String = "",
    val series: String = "",
    val number: String = "",
    val writer: String = "",
    val summary: String = "",
    val languageIso: String = "",
    val direction: ComicPageDirection = ComicPageDirection.LTR,
    val coverPageIndex: Int? = null,
    val doublePageIndices: Set<Int> = emptySet(),
    val pageDescriptions: Map<Int, String> = emptyMap(),
)

data class PackagedComicResult(
    val epubFile: File,
    val sourceSha256: String,
    val pageCount: Int,
    val direction: ComicPageDirection,
    val title: String,
)

/**
 * CBZ and image-folder comic/manga importer (#210).
 *
 * Strictly separate from EPUB illustration handling (#189):
 * - Predictable natural numeric filename ordering (`page1, page2, page10`)
 * - Optional `ComicInfo.xml` metadata (title, writer, summary, RTL manga direction, cover/spread hints)
 * - Bounded archive and image size guards
 * - Portrait single-page and LTR/RTL two-page spread planning
 * - Deterministic EPUB packaging for library storage, bounded decoding, zoom, and cold resume
 */
object CbzComicImporter {

    const val MAX_COMIC_PAGES = 2_000
    const val MAX_SINGLE_IMAGE_BYTES = 32L * 1024L * 1024L
    const val MAX_TOTAL_IMAGE_BYTES = 512L * 1024L * 1024L

    private val SUPPORTED_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

    fun isSupportedImageName(entryName: String): Boolean {
        val norm = entryName.replace('\\', '/')
        if (norm.endsWith("/")) return false
        val segments = norm.split('/')
        if (segments.any { it.startsWith("__MACOSX") || it.startsWith(".") || it == ".." }) return false
        val base = segments.lastOrNull().orEmpty()
        if (base.equals("Thumbs.db", ignoreCase = true) || base.equals("desktop.ini", ignoreCase = true)) return false
        val ext = base.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_IMAGE_EXTS
    }

    /**
     * Natural numeric comparator for comic page paths (`page2.png` < `page10.png`,
     * `ch1/02.jpg` < `ch1/10.jpg`, case-insensitive with deterministic tie-breaking).
     */
    fun naturalCompare(a: String, b: String): Int {
        val na = a.replace('\\', '/')
        val nb = b.replace('\\', '/')
        var ia = 0
        var ib = 0
        while (ia < na.length && ib < nb.length) {
            val ca = na[ia]
            val cb = nb[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < na.length && na[ea].isDigit()) ea++
                var eb = ib
                while (eb < nb.length && nb[eb].isDigit()) eb++
                val numA = na.substring(ia, ea).trimStart('0').ifEmpty { "0" }
                val numB = nb.substring(ib, eb).trimStart('0').ifEmpty { "0" }
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
                // Shorter zero-padding sorts first if values are equal
                val rawLenCmp = (ea - ia).compareTo(eb - ib)
                if (rawLenCmp != 0) return rawLenCmp
                ia = ea
                ib = eb
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                ia++
                ib++
            }
        }
        if (na.length != nb.length) return na.length.compareTo(nb.length)
        return na.compareTo(nb)
    }

    fun sortImageNamesNaturally(names: Iterable<String>): List<String> =
        names.filter(::isSupportedImageName).sortedWith(::naturalCompare)

    /**
     * Plans portrait single-page or LTR/RTL two-page spreads from ordered comic pages (#210).
     * Cover pages and double-page spreads always stand alone; RTL places the first page on the right.
     */
    fun planSpreads(
        pages: List<ComicPageMeta>,
        direction: ComicPageDirection,
        spreadMode: ComicSpreadMode,
    ): List<ComicSpread> {
        if (pages.isEmpty()) return emptyList()
        if (spreadMode == ComicSpreadMode.SINGLE_PORTRAIT) {
            return pages.map { p ->
                ComicSpread(
                    leftPage = if (direction == ComicPageDirection.LTR) p else null,
                    rightPage = if (direction == ComicPageDirection.RTL) p else null,
                    readingOrderPages = listOf(p),
                )
            }
        }
        val out = ArrayList<ComicSpread>(pages.size)
        var i = 0
        while (i < pages.size) {
            val first = pages[i]
            val second = pages.getOrNull(i + 1)
            val canPair = second != null &&
                !first.isCover &&
                !first.isDoublePage &&
                !second.isCover &&
                !second.isDoublePage
            if (canPair && second != null) {
                if (direction == ComicPageDirection.RTL) {
                    out.add(ComicSpread(leftPage = second, rightPage = first, readingOrderPages = listOf(first, second)))
                } else {
                    out.add(ComicSpread(leftPage = first, rightPage = second, readingOrderPages = listOf(first, second)))
                }
                i += 2
            } else {
                out.add(
                    ComicSpread(
                        leftPage = if (direction == ComicPageDirection.LTR) first else null,
                        rightPage = if (direction == ComicPageDirection.RTL) first else null,
                        readingOrderPages = listOf(first),
                    )
                )
                i += 1
            }
        }
        return out
    }

    fun parseComicInfoXml(xml: String): ComicInfoMetadata {
        fun tagValue(name: String): String {
            val re = Regex("""<$name\b[^>]*>(.*?)</$name>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            return re.find(xml)?.groupValues?.get(1)?.let(::xmlUnescape)?.trim().orEmpty()
        }
        val manga = tagValue("Manga").lowercase(Locale.ROOT)
        val direction = if (manga == "yes" || manga == "yesandrighttoleft") {
            ComicPageDirection.RTL
        } else {
            ComicPageDirection.LTR
        }

        var coverIdx: Int? = null
        val doublePages = LinkedHashSet<Int>()
        val pageDescs = LinkedHashMap<Int, String>()
        val pageRe = Regex("""<Page\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        val attrRe = Regex("""([a-zA-Z_:][a-zA-Z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        for (m in pageRe.findAll(xml)) {
            val attrs = LinkedHashMap<String, String>()
            for (am in attrRe.findAll(m.groupValues[1])) {
                attrs[am.groupValues[1].lowercase(Locale.ROOT)] = xmlUnescape(am.groupValues[2].ifEmpty { am.groupValues[3] })
            }
            val idx = attrs["image"]?.toIntOrNull() ?: continue
            if (attrs["type"]?.equals("FrontCover", ignoreCase = true) == true && coverIdx == null) {
                coverIdx = idx
            }
            if (attrs["doublepage"]?.equals("true", ignoreCase = true) == true) {
                doublePages.add(idx)
            }
            val desc = (attrs["bookmark"] ?: attrs["key"] ?: "").trim()
            if (desc.isNotEmpty()) {
                pageDescs[idx] = desc
            }
        }

        return ComicInfoMetadata(
            title = tagValue("Title"),
            series = tagValue("Series"),
            number = tagValue("Number"),
            writer = tagValue("Writer"),
            summary = tagValue("Summary"),
            languageIso = tagValue("LanguageISO"),
            direction = direction,
            coverPageIndex = coverIdx,
            doublePageIndices = doublePages,
            pageDescriptions = pageDescs,
        )
    }

    /** Returns true if a non-EPUB ZIP archive contains at least one supported comic image and no `.fb2`. */
    fun looksLikeCbzZip(file: File): Boolean = try {
        ZipFile(file).use { zip ->
            var hasImage = false
            val entries = zip.entries()
            var inspected = 0
            while (entries.hasMoreElements() && inspected < 4096) {
                val e = entries.nextElement()
                inspected++
                if (e.isDirectory) continue
                val lower = e.name.lowercase(Locale.ROOT)
                if (lower.endsWith(".fb2")) return false
                if (isSupportedImageName(e.name)) {
                    hasImage = true
                }
            }
            hasImage
        }
    } catch (_: Exception) {
        false
    }

    fun packageCbzToEpub(
        cbzFile: File,
        displayName: String?,
        targetEpub: File,
    ): PackagedComicResult {
        val zip = try {
            ZipFile(cbzFile)
        } catch (e: Exception) {
            throw CbzImportException("Invalid or corrupted CBZ archive.", e)
        }
        zip.use { z ->
            val rawNames = ArrayList<String>()
            var comicInfoXml: String? = null
            val entries = z.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                if (e.name.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true)) {
                    if (comicInfoXml == null && e.size in 1L..1_048_576L) {
                        comicInfoXml = z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }
                    }
                } else if (isSupportedImageName(e.name)) {
                    rawNames.add(e.name)
                }
            }
            val orderedNames = sortImageNamesNaturally(rawNames)
            if (orderedNames.isEmpty()) {
                throw CbzImportException("CBZ archive contains no supported images.")
            }
            if (orderedNames.size > MAX_COMIC_PAGES) {
                throw CbzImportException("CBZ archive exceeds maximum page limit ($MAX_COMIC_PAGES).")
            }

            val meta = comicInfoXml?.let(::parseComicInfoXml) ?: ComicInfoMetadata()
            val fallbackTitle = BookImportRegistry.stripKnownExtension(displayName)
                ?.takeIf { it.isNotBlank() }
                ?: cbzFile.nameWithoutExtension.ifBlank { "Comic" }

            return writeComicEpub(
                orderedNames = orderedNames,
                meta = meta,
                fallbackTitle = fallbackTitle,
                targetEpub = targetEpub,
                readImageBytes = { name ->
                    val entry = z.getEntry(name)
                        ?: throw CbzImportException("Missing comic page entry: $name")
                    readBoundedBytes(z.getInputStream(entry), MAX_SINGLE_IMAGE_BYTES, name)
                },
            )
        }
    }

    fun packageImageFolderToEpub(
        folderDir: File,
        displayName: String?,
        targetEpub: File,
    ): PackagedComicResult {
        if (!folderDir.exists() || !folderDir.isDirectory) {
            throw CbzImportException("Selected comic folder does not exist.")
        }
        val basePath = folderDir.toPath().normalize()
        val filesByRel = LinkedHashMap<String, File>()
        var comicInfoXml: String? = null
        folderDir.walkTopDown().forEach { f ->
            if (!f.isFile) return@forEach
            val rel = basePath.relativize(f.toPath().normalize()).toString().replace('\\', '/')
            if (f.name.equals("ComicInfo.xml", ignoreCase = true) && comicInfoXml == null && f.length() in 1L..1_048_576L) {
                comicInfoXml = f.readText(Charsets.UTF_8)
            } else if (isSupportedImageName(rel)) {
                filesByRel[rel] = f
            }
        }
        val orderedNames = sortImageNamesNaturally(filesByRel.keys)
        if (orderedNames.isEmpty()) {
            throw CbzImportException("Image folder contains no supported images.")
        }
        if (orderedNames.size > MAX_COMIC_PAGES) {
            throw CbzImportException("Image folder exceeds maximum page limit ($MAX_COMIC_PAGES).")
        }

        val meta = comicInfoXml?.let(::parseComicInfoXml) ?: ComicInfoMetadata()
        val fallbackTitle = displayName?.takeIf { it.isNotBlank() }
            ?: folderDir.name.ifBlank { "Comic Folder" }

        return writeComicEpub(
            orderedNames = orderedNames,
            meta = meta,
            fallbackTitle = fallbackTitle,
            targetEpub = targetEpub,
            readImageBytes = { rel ->
                val f = filesByRel[rel] ?: throw CbzImportException("Missing image file: $rel")
                if (f.length() > MAX_SINGLE_IMAGE_BYTES) {
                    throw CbzImportException("Comic image exceeds size limit: $rel")
                }
                f.readBytes()
            },
        )
    }

    private fun writeComicEpub(
        orderedNames: List<String>,
        meta: ComicInfoMetadata,
        fallbackTitle: String,
        targetEpub: File,
        readImageBytes: (String) -> ByteArray,
    ): PackagedComicResult {
        val title = when {
            meta.title.isNotBlank() -> meta.title
            meta.series.isNotBlank() && meta.number.isNotBlank() -> "${meta.series} #${meta.number}"
            meta.series.isNotBlank() -> meta.series
            else -> fallbackTitle
        }
        val author = meta.writer.ifBlank { "Unknown" }
        val lang = meta.languageIso.ifBlank { "en" }
        val ppd = if (meta.direction == ComicPageDirection.RTL) "rtl" else "ltr"
        val coverIdx = (meta.coverPageIndex ?: 0).coerceIn(0, orderedNames.lastIndex)

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("HOLOS_COMIC_V1\n".toByteArray(Charsets.UTF_8))
        digest.update("$ppd\n".toByteArray(Charsets.UTF_8))

        val manifestSb = StringBuilder()
        val spineSb = StringBuilder()
        val navLiSb = StringBuilder()

        var totalBytes = 0L
        targetEpub.parentFile?.mkdirs()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(targetEpub))).use { zos ->
            // Uncompressed mimetype entry first per EPUB 3 spec
            val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimeBytes.size.toLong()
                compressedSize = mimeBytes.size.toLong()
                crc = CRC32().apply { update(mimeBytes) }.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mimeBytes)
            zos.closeEntry()

            writeTextEntry(
                zos,
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )

            for (i in orderedNames.indices) {
                val srcName = orderedNames[i]
                val imgBytes = readImageBytes(srcName)
                totalBytes += imgBytes.size.toLong()
                if (totalBytes > MAX_TOTAL_IMAGE_BYTES) {
                    throw CbzImportException("Comic archive exceeds total image size budget.")
                }
                digest.update(srcName.toByteArray(Charsets.UTF_8))
                digest.update(0)
                digest.update(imgBytes)

                val pageNum = i + 1
                val padded = String.format(Locale.ROOT, "%04d", pageNum)
                val ext = srcName.substringAfterLast('.', "jpg").lowercase(Locale.ROOT)
                val mediaType = imageMediaType(ext)
                val imgRel = "images/p$padded.$ext"
                val xhtmlRel = "pages/p$padded.xhtml"

                zos.putNextEntry(ZipEntry("OEBPS/$imgRel"))
                zos.write(imgBytes)
                zos.closeEntry()

                val altDesc = meta.pageDescriptions[i]?.takeIf { it.isNotBlank() } ?: "Page $pageNum"
                val xhtml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="${xmlEscape(lang)}">
                      <head><title>${xmlEscape(altDesc)}</title></head>
                      <body>
                        <figure>
                          <img src="../$imgRel" alt="${xmlEscape(altDesc)}"/>
                        </figure>
                      </body>
                    </html>
                """.trimIndent()
                writeTextEntry(zos, "OEBPS/$xhtmlRel", xhtml)

                val coverProp = if (i == coverIdx) """ properties="cover-image"""" else ""
                manifestSb.append("""    <item id="img_$padded" href="$imgRel" media-type="$mediaType"$coverProp/>""").append('\n')
                manifestSb.append("""    <item id="page_$padded" href="$xhtmlRel" media-type="application/xhtml+xml"/>""").append('\n')
                spineSb.append("""    <itemref idref="page_$padded"/>""").append('\n')
                navLiSb.append("""      <li><a href="$xhtmlRel">${xmlEscape(altDesc)}</a></li>""").append('\n')
            }

            val navXhtml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                  <head><title>${xmlEscape(title)}</title></head>
                  <body>
                    <nav epub:type="toc"><ol>
                $navLiSb    </ol></nav>
                  </body>
                </html>
            """.trimIndent()
            writeTextEntry(zos, "OEBPS/nav.xhtml", navXhtml)

            val descTag = if (meta.summary.isNotBlank()) "    <dc:description>${xmlEscape(meta.summary)}</dc:description>\n" else ""
            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>${xmlEscape(title)}</dc:title>
                    <dc:creator>${xmlEscape(author)}</dc:creator>
                    <dc:language>${xmlEscape(lang)}</dc:language>
                $descTag    <meta property="rendition:layout">pre-paginated</meta>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                $manifestSb  </manifest>
                  <spine page-progression-direction="$ppd">
                $spineSb  </spine>
                </package>
            """.trimIndent()
            writeTextEntry(zos, "OEBPS/package.opf", opf)
        }

        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        return PackagedComicResult(
            epubFile = targetEpub,
            sourceSha256 = shaHex,
            pageCount = orderedNames.size,
            direction = meta.direction,
            title = title,
        )
    }

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Long, name: String): ByteArray {
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16_384)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw CbzImportException("Comic image exceeds size limit: $name")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun writeTextEntry(zos: ZipOutputStream, path: String, content: String) {
        zos.putNextEntry(ZipEntry(path))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun imageMediaType(ext: String): String = when (ext) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> "image/jpeg"
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun xmlUnescape(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}
