package com.holos.reader.epub

import java.util.zip.ZipFile

enum class DaisyVersion(val label: String) {
    DAISY_2_02("DAISY 2.02"),
    DAISY_3("DAISY 3 (ANSI/NISO Z39.86)"),
    UNSUPPORTED("Unsupported / Non-DAISY"),
}

enum class DaisyModality(val label: String) {
    TEXT_ONLY("text-only"),
    AUDIO_ONLY("audio-only"),
    SYNCHRONIZED_TEXT_AUDIO("synchronized text+audio"),
    INVALID("invalid"),
}

data class DaisyHeading(
    val level: Int,
    val title: String,
    val targetHref: String,
    val fragment: String? = null,
)

data class DaisyPageMarker(
    val label: String,
    val pageType: String,
    val targetHref: String,
    val fragment: String? = null,
)

data class DaisyNoteRef(
    val id: String,
    val label: String,
    val targetHref: String,
    val fragment: String? = null,
    val isSkippable: Boolean = true,
)

data class DaisySyncClip(
    val smilPath: String,
    val textHref: String?,
    val audioHref: String?,
    val clipBeginMs: Long,
    val clipEndMs: Long?,
    val isSkippable: Boolean = false,
)

data class DaisyEvaluationReport(
    val version: DaisyVersion,
    val modality: DaisyModality,
    val title: String? = null,
    val identifier: String? = null,
    val headings: List<DaisyHeading> = emptyList(),
    val pageMarkers: List<DaisyPageMarker> = emptyList(),
    val notes: List<DaisyNoteRef> = emptyList(),
    val syncClips: List<DaisySyncClip> = emptyList(),
    val audioEntries: List<String> = emptyList(),
    val missingAudioEntries: List<String> = emptyList(),
    val isDrmProtected: Boolean = false,
    val errors: List<String> = emptyList(),
    val supportedForDirectReading: Boolean = false,
) {
    val isValidDaisyPackage: Boolean
        get() = version != DaisyVersion.UNSUPPORTED && modality != DaisyModality.INVALID && !isDrmProtected && errors.isEmpty()
}

/**
 * Deterministic pure-JVM DAISY 2.02 and DAISY 3 (ANSI/NISO Z39.86) package inspector
 * for Issue #217 evaluation and unsupported-package diagnostics.
 *
 * Distinguishes:
 * - DAISY 2.02 (`ncc.html` + SMIL 1.0 `clip-begin="npt=..."` + XHTML/HTML + audio)
 * - DAISY 3 (`.opf` + `.ncx` + DTBook `.xml` + SMIL 2.0 `clipBegin`/`customTest` + audio)
 * - Modality: `TEXT_ONLY`, `AUDIO_ONLY`, `SYNCHRONIZED_TEXT_AUDIO`
 * - Unsupported / damaged / DRM-protected packages with explicit error reasons.
 */
object DaisyPackageEvaluator {

    private val AUDIO_EXTS = setOf("wav", "mp3", "m4a", "aac", "ogg", "opus")
    private val SKIPPABLE_CUSTOM_TESTS = setOf("footnote", "noteref", "note", "prodnote", "sidebar", "pagenum")

    fun inspectZip(zip: ZipFile): DaisyEvaluationReport {
        val entries = zip.entries().asSequence().filter { !it.isDirectory }.map { normalizePath(it.name) }.toList()
        if (entries.isEmpty()) {
            return DaisyEvaluationReport(
                version = DaisyVersion.UNSUPPORTED,
                modality = DaisyModality.INVALID,
                errors = listOf("UNSUPPORTED_PACKAGE: Archive is empty."),
            )
        }

        // Check for PDTB / DRM protection markers
        val drmMarkers = entries.filter {
            it.endsWith(".pdtb", ignoreCase = true) ||
                it.endsWith("pdtb.xml", ignoreCase = true) ||
                it.equals("META-INF/encryption.xml", ignoreCase = true)
        }
        if (drmMarkers.isNotEmpty()) {
            return DaisyEvaluationReport(
                version = DaisyVersion.UNSUPPORTED,
                modality = DaisyModality.INVALID,
                isDrmProtected = true,
                errors = listOf("UNSUPPORTED_DRM: Protected DAISY/PDTB package (${drmMarkers.joinToString()}) is not supported."),
            )
        }

        // 1. Detect DAISY 2.02 via ncc.html
        val nccEntry = entries.firstOrNull {
            val base = it.substringAfterLast('/')
            base.equals("ncc.html", ignoreCase = true) || base.equals("ncc.htm", ignoreCase = true)
        }
        if (nccEntry != null) {
            return inspectDaisy202(zip, nccEntry, entries)
        }

        // 2. Detect DAISY 3 via .opf referencing DTBook / DAISY 3 NCX / dtb: metadata
        val opfEntry = entries.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
        if (opfEntry != null) {
            val opfXml = readEntryText(zip, opfEntry).orEmpty()
            val isDaisy3 = opfXml.contains("application/x-dtbook+xml", ignoreCase = true) ||
                opfXml.contains("dtb:multimediaType", ignoreCase = true) ||
                opfXml.contains("dtb:multimediaContent", ignoreCase = true) ||
                (opfXml.contains("application/x-dtbncx+xml", ignoreCase = true) &&
                    !entries.any { it.equals("META-INF/container.xml", ignoreCase = true) })
            if (isDaisy3) {
                return inspectDaisy3(zip, opfEntry, opfXml, entries)
            }
            return DaisyEvaluationReport(
                version = DaisyVersion.UNSUPPORTED,
                modality = DaisyModality.INVALID,
                errors = listOf("UNSUPPORTED_PACKAGE: Found OPF ($opfEntry) without DAISY 3 DTBook/dtb metadata (use standard EPUB importer if EPUB)."),
            )
        }

        return DaisyEvaluationReport(
            version = DaisyVersion.UNSUPPORTED,
            modality = DaisyModality.INVALID,
            errors = listOf("UNSUPPORTED_PACKAGE: Missing DAISY 2.02 ncc.html and DAISY 3 .opf package file."),
        )
    }

    private fun inspectDaisy202(zip: ZipFile, nccPath: String, allEntries: List<String>): DaisyEvaluationReport {
        val nccHtml = readEntryText(zip, nccPath)
            ?: return DaisyEvaluationReport(
                version = DaisyVersion.DAISY_2_02,
                modality = DaisyModality.INVALID,
                errors = listOf("MALFORMED_DAISY_202: Unable to read $nccPath."),
            )
        val nccDir = parentDir(nccPath)
        val title = extractMetaContent(nccHtml, "dc:title")
            ?: extractTagInnerText(nccHtml, "title")
        val identifier = extractMetaContent(nccHtml, "dc:identifier")
        val multimediaType = extractMetaContent(nccHtml, "ncc:multimediaType")?.lowercase().orEmpty()

        val headings = ArrayList<DaisyHeading>()
        val pageMarkers = ArrayList<DaisyPageMarker>()
        val notes = ArrayList<DaisyNoteRef>()
        val referencedSmils = LinkedHashSet<String>()
        val referencedHtmlContent = LinkedHashSet<String>()

        // Parse h1-h6 headings in NCC
        val reHeading = Regex("""<h([1-6])\b[^>]*>(.*?)</h\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in reHeading.findAll(nccHtml)) {
            val level = m.groupValues[1].toIntOrNull() ?: 1
            val inner = m.groupValues[2]
            val href = extractFirstHref(inner).orEmpty()
            val label = stripTags(inner).trim()
            if (label.isNotEmpty()) {
                val (filePart, frag) = splitHref(href)
                val resolved = resolvePath(nccDir, filePart)
                if (resolved.endsWith(".smil", ignoreCase = true)) referencedSmils.add(resolved)
                else if (resolved.endsWith(".html", ignoreCase = true) || resolved.endsWith(".xhtml", ignoreCase = true)) {
                    referencedHtmlContent.add(resolved)
                }
                headings.add(DaisyHeading(level, label, resolved, frag))
            }
        }

        // Parse page markers (<span class="page-normal|page-front|page-special">) and notes (<span class="noteref|note|prodnote|sidebar">)
        val reSpan = Regex("""<span\b([^>]*)>(.*?)</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in reSpan.findAll(nccHtml)) {
            val attrs = m.groupValues[1]
            val cls = fastAttr(attrs, "class")?.lowercase().orEmpty()
            val id = fastAttr(attrs, "id").orEmpty()
            val inner = m.groupValues[2]
            val href = extractFirstHref(inner).orEmpty()
            val label = stripTags(inner).trim()
            val (filePart, frag) = splitHref(href)
            val resolved = resolvePath(nccDir, filePart)
            if (resolved.endsWith(".smil", ignoreCase = true)) referencedSmils.add(resolved)
            when {
                cls.contains("page-") -> {
                    pageMarkers.add(DaisyPageMarker(label.ifEmpty { id }, cls, resolved, frag))
                }
                cls.contains("noteref") || cls.contains("note") || cls.contains("prodnote") || cls.contains("sidebar") -> {
                    notes.add(DaisyNoteRef(id.ifEmpty { "note_${notes.size}" }, label.ifEmpty { id }, resolved, frag, isSkippable = true))
                }
            }
        }

        // Also scan any SMIL files present in the archive
        val smilFiles = LinkedHashSet<String>(referencedSmils)
        allEntries.filter { it.endsWith(".smil", ignoreCase = true) }.forEach { smilFiles.add(it) }

        val syncClips = ArrayList<DaisySyncClip>()
        val missingAudio = LinkedHashSet<String>()
        val audioEntries = allEntries.filter { extOf(it) in AUDIO_EXTS }
        val entrySetLower = allEntries.map { it.lowercase() }.toSet()

        for (smilPath in smilFiles) {
            val smilXml = readEntryText(zip, smilPath) ?: continue
            val parsedClips = parseDaisySmil(smilXml, smilPath)
            for (clip in parsedClips) {
                syncClips.add(clip)
                clip.textHref?.let { t ->
                    val tf = splitHref(t).first
                    if (tf.endsWith(".html", ignoreCase = true) || tf.endsWith(".xhtml", ignoreCase = true)) {
                        if (!tf.equals(nccPath, ignoreCase = true)) referencedHtmlContent.add(tf)
                    }
                }
                clip.audioHref?.let { a ->
                    if (a.lowercase() !in entrySetLower) {
                        missingAudio.add(a)
                    }
                }
            }
        }

        // Also inspect content XHTML/HTML files for notes/headings if text-only or synchronized
        val contentHtmlFiles = allEntries.filter {
            (it.endsWith(".html", ignoreCase = true) || it.endsWith(".xhtml", ignoreCase = true)) &&
                !it.equals(nccPath, ignoreCase = true)
        }
        for (htmlPath in (referencedHtmlContent + contentHtmlFiles)) {
            val html = readEntryText(zip, htmlPath) ?: continue
            extractNotesFromContent(html, htmlPath, notes)
        }

        val hasTextContent = contentHtmlFiles.isNotEmpty() || multimediaType.contains("text")
        val hasAudioContent = audioEntries.isNotEmpty() || syncClips.any { it.audioHref != null }
        val hasTextSync = syncClips.any { c ->
            val tf = c.textHref?.let { splitHref(it).first }
            tf != null && !tf.equals(nccPath, ignoreCase = true)
        }

        val modality = when {
            hasAudioContent && (hasTextSync || (hasTextContent && multimediaType.contains("audiofulltext"))) ->
                DaisyModality.SYNCHRONIZED_TEXT_AUDIO
            hasAudioContent && !hasTextContent -> DaisyModality.AUDIO_ONLY
            hasTextContent && !hasAudioContent -> DaisyModality.TEXT_ONLY
            hasAudioContent -> DaisyModality.AUDIO_ONLY
            else -> DaisyModality.INVALID
        }

        val errors = ArrayList<String>()
        if (modality == DaisyModality.INVALID) {
            errors.add("MALFORMED_DAISY_202: Neither playable audio nor text content found.")
        }
        if (missingAudio.isNotEmpty()) {
            errors.add("MISSING_AUDIO: Referenced audio entries not found: ${missingAudio.joinToString()}")
        }

        return DaisyEvaluationReport(
            version = DaisyVersion.DAISY_2_02,
            modality = modality,
            title = title,
            identifier = identifier,
            headings = headings,
            pageMarkers = pageMarkers,
            notes = notes,
            syncClips = syncClips,
            audioEntries = audioEntries,
            missingAudioEntries = missingAudio.toList(),
            errors = errors,
            supportedForDirectReading = false,
        )
    }

    private fun inspectDaisy3(zip: ZipFile, opfPath: String, opfXml: String, allEntries: List<String>): DaisyEvaluationReport {
        val opfDir = parentDir(opfPath)
        val title = extractTagInnerText(opfXml, "dc:title")
        val identifier = extractTagInnerText(opfXml, "dc:identifier")
        val multimediaType = extractMetaContent(opfXml, "dtb:multimediaType")?.lowercase().orEmpty()

        val manifestItems = ArrayList<Triple<String, String, String>>() // id, resolvedHref, mediaType
        val reItem = Regex("""<item\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        for (m in reItem.findAll(opfXml)) {
            val attrs = m.groupValues[1]
            val id = fastAttr(attrs, "id") ?: continue
            val href = fastAttr(attrs, "href") ?: continue
            val mt = fastAttr(attrs, "media-type").orEmpty()
            manifestItems.add(Triple(id, resolvePath(opfDir, href), mt))
        }

        val ncxPath = manifestItems.firstOrNull {
            it.third.equals("application/x-dtbncx+xml", ignoreCase = true) || it.second.endsWith(".ncx", ignoreCase = true)
        }?.second ?: allEntries.firstOrNull { it.endsWith(".ncx", ignoreCase = true) }

        val dtbookPaths = manifestItems.filter {
            it.third.equals("application/x-dtbook+xml", ignoreCase = true) ||
                (it.second.endsWith(".xml", ignoreCase = true) && !it.second.endsWith(".ncx", ignoreCase = true) && !it.second.endsWith(".smil", ignoreCase = true))
        }.map { it.second }.distinct()

        val smilPaths = manifestItems.filter {
            it.third.equals("application/smil", ignoreCase = true) ||
                it.third.equals("application/smil+xml", ignoreCase = true) ||
                it.second.endsWith(".smil", ignoreCase = true)
        }.map { it.second }.distinct()

        val headings = ArrayList<DaisyHeading>()
        val pageMarkers = ArrayList<DaisyPageMarker>()
        val notes = ArrayList<DaisyNoteRef>()

        // Parse NCX navMap + pageList + navList
        if (ncxPath != null) {
            val ncxXml = readEntryText(zip, ncxPath).orEmpty()
            val ncxDir = parentDir(ncxPath)
            parseNcxStructure(ncxXml, ncxDir, headings, pageMarkers, notes)
        }

        // Parse DTBook XML for headings, <pagenum>, <noteref>/<note>/<prodnote>
        var hasReadableDtbook = false
        for (dtPath in dtbookPaths) {
            val xml = readEntryText(zip, dtPath) ?: continue
            if (xml.contains("<dtbook", ignoreCase = true) || xml.contains("<book", ignoreCase = true)) {
                hasReadableDtbook = true
            }
            if (headings.isEmpty()) {
                val reH = Regex("""<h([1-6])\b[^>]*>(.*?)</h\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                for (m in reH.findAll(xml)) {
                    val lvl = m.groupValues[1].toIntOrNull() ?: 1
                    val txt = stripTags(m.groupValues[2]).trim()
                    if (txt.isNotEmpty()) headings.add(DaisyHeading(lvl, txt, dtPath, null))
                }
            }
            if (pageMarkers.isEmpty()) {
                val rePg = Regex("""<pagenum\b([^>]*)>(.*?)</pagenum>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                for (m in rePg.findAll(xml)) {
                    val id = fastAttr(m.groupValues[1], "id")
                    val pageType = fastAttr(m.groupValues[1], "page") ?: "normal"
                    val label = stripTags(m.groupValues[2]).trim()
                    if (label.isNotEmpty()) pageMarkers.add(DaisyPageMarker(label, pageType, dtPath, id))
                }
            }
            extractNotesFromContent(xml, dtPath, notes)
        }

        val syncClips = ArrayList<DaisySyncClip>()
        val missingAudio = LinkedHashSet<String>()
        val audioEntries = allEntries.filter { extOf(it) in AUDIO_EXTS }
        val entrySetLower = allEntries.map { it.lowercase() }.toSet()

        for (smilPath in smilPaths) {
            val smilXml = readEntryText(zip, smilPath) ?: continue
            for (clip in parseDaisySmil(smilXml, smilPath)) {
                syncClips.add(clip)
                clip.audioHref?.let { a ->
                    if (a.lowercase() !in entrySetLower) missingAudio.add(a)
                }
            }
        }

        val hasAudio = audioEntries.isNotEmpty() || syncClips.any { it.audioHref != null }
        val hasText = hasReadableDtbook || multimediaType.contains("text")
        val modality = when {
            hasText && hasAudio -> DaisyModality.SYNCHRONIZED_TEXT_AUDIO
            hasAudio && !hasText -> DaisyModality.AUDIO_ONLY
            hasText && !hasAudio -> DaisyModality.TEXT_ONLY
            else -> DaisyModality.INVALID
        }

        val errors = ArrayList<String>()
        if (modality == DaisyModality.INVALID) {
            errors.add("MALFORMED_DAISY_3: Neither DTBook text nor audio resources found.")
        }
        if (missingAudio.isNotEmpty()) {
            errors.add("MISSING_AUDIO: Referenced audio entries not found: ${missingAudio.joinToString()}")
        }

        return DaisyEvaluationReport(
            version = DaisyVersion.DAISY_3,
            modality = modality,
            title = title,
            identifier = identifier,
            headings = headings,
            pageMarkers = pageMarkers,
            notes = notes,
            syncClips = syncClips,
            audioEntries = audioEntries,
            missingAudioEntries = missingAudio.toList(),
            errors = errors,
            supportedForDirectReading = false,
        )
    }

    private fun parseNcxStructure(
        ncxXml: String,
        ncxDir: String,
        headings: MutableList<DaisyHeading>,
        pageMarkers: MutableList<DaisyPageMarker>,
        notes: MutableList<DaisyNoteRef>,
    ) {
        val reNavPoint = Regex(
            """<navPoint\b([^>]*)>.*?<text>(.*?)</text>.*?<content\b[^>]*src\s*=\s*["']([^"']+)["']""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        for (m in reNavPoint.findAll(ncxXml)) {
            val attrs = m.groupValues[1]
            val cls = fastAttr(attrs, "class")?.lowercase().orEmpty()
            val level = Regex("""h([1-6])""").find(cls)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val label = stripTags(m.groupValues[2]).trim()
            val (filePart, frag) = splitHref(m.groupValues[3])
            if (label.isNotEmpty()) {
                headings.add(DaisyHeading(level, label, resolvePath(ncxDir, filePart), frag))
            }
        }
        val rePageTarget = Regex(
            """<pageTarget\b([^>]*)>.*?<text>(.*?)</text>.*?<content\b[^>]*src\s*=\s*["']([^"']+)["']""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        for (m in rePageTarget.findAll(ncxXml)) {
            val type = fastAttr(m.groupValues[1], "type") ?: "normal"
            val label = stripTags(m.groupValues[2]).trim()
            val (filePart, frag) = splitHref(m.groupValues[3])
            if (label.isNotEmpty()) {
                pageMarkers.add(DaisyPageMarker(label, type, resolvePath(ncxDir, filePart), frag))
            }
        }
        val reNavTarget = Regex(
            """<navTarget\b([^>]*)>.*?<text>(.*?)</text>.*?<content\b[^>]*src\s*=\s*["']([^"']+)["']""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        for (m in reNavTarget.findAll(ncxXml)) {
            val id = fastAttr(m.groupValues[1], "id") ?: "nt_${notes.size}"
            val label = stripTags(m.groupValues[2]).trim()
            val (filePart, frag) = splitHref(m.groupValues[3])
            if (label.isNotEmpty()) {
                notes.add(DaisyNoteRef(id, label, resolvePath(ncxDir, filePart), frag, isSkippable = true))
            }
        }
    }

    private fun extractNotesFromContent(xml: String, filePath: String, notes: MutableList<DaisyNoteRef>) {
        val reNote = Regex("""<(note|prodnote|noteref|aside)\b([^>]*)>(.*?)</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        for (m in reNote.findAll(xml)) {
            val tag = m.groupValues[1].lowercase()
            val attrs = m.groupValues[2]
            val id = fastAttr(attrs, "id") ?: "note_${notes.size}"
            val idref = fastAttr(attrs, "idref")?.removePrefix("#")
            val label = stripTags(m.groupValues[3]).trim().take(80)
            if (label.isNotEmpty() && notes.none { it.id == id && it.targetHref == filePath }) {
                notes.add(DaisyNoteRef(id, label, filePath, idref ?: id, isSkippable = tag != "noteref"))
            }
        }
    }

    /**
     * Parses both DAISY 2.02 SMIL 1.0 (`clip-begin="npt=1.200s"`) and DAISY 3 SMIL 2.0
     * (`clipBegin="0:00:01.200"`, `customTest="footnote"`).
     */
    private fun parseDaisySmil(smilXml: String, smilPath: String): List<DaisySyncClip> {
        val smilDir = parentDir(smilPath)
        val out = ArrayList<DaisySyncClip>()
        val rePar = Regex("""<par\b([^>]*)>(.*?)</par>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val reText = Regex("""<text\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        val reAudio = Regex("""<audio\b([^>]*)/?>""", RegexOption.IGNORE_CASE)

        for (m in rePar.findAll(smilXml)) {
            val parAttrs = m.groupValues[1]
            val body = m.groupValues[2]
            val customTest = fastAttr(parAttrs, "customTest")?.lowercase().orEmpty()
            val systemRequired = fastAttr(parAttrs, "system-required")?.lowercase().orEmpty()
            val cls = fastAttr(parAttrs, "class")?.lowercase().orEmpty()
            val skippable = customTest in SKIPPABLE_CUSTOM_TESTS ||
                systemRequired.contains("footnote") ||
                cls.contains("footnote") || cls.contains("note") || cls.contains("pagenum")

            val textSrc = reText.find(body)?.groupValues?.get(1)?.let { fastAttr(it, "src") }
            val resolvedText = textSrc?.let { raw ->
                val (f, frag) = splitHref(raw)
                val p = resolvePath(smilDir, f)
                if (frag != null) "$p#$frag" else p
            }

            val audioMatch = reAudio.find(body)?.groupValues?.get(1)
            val audioSrc = audioMatch?.let { fastAttr(it, "src") }
            val resolvedAudio = audioSrc?.let { resolvePath(smilDir, splitHref(it).first) }
            val rawBegin = audioMatch?.let { fastAttr(it, "clipBegin") ?: fastAttr(it, "clip-begin") }
            val rawEnd = audioMatch?.let { fastAttr(it, "clipEnd") ?: fastAttr(it, "clip-end") }
            val beginMs = parseNptOrSmilMs(rawBegin) ?: 0L
            val endMs = parseNptOrSmilMs(rawEnd)

            if (resolvedText != null || resolvedAudio != null) {
                out.add(
                    DaisySyncClip(
                        smilPath = smilPath,
                        textHref = resolvedText,
                        audioHref = resolvedAudio,
                        clipBeginMs = beginMs,
                        clipEndMs = endMs,
                        isSkippable = skippable,
                    )
                )
            }
        }
        return out
    }

    fun parseNptOrSmilMs(raw: String?): Long? {
        val cleaned = raw?.trim()?.removePrefix("npt=")?.removePrefix("NPT=")?.trim()
        return SmilClockParser.parseMs(cleaned)
    }

    private fun extractMetaContent(xml: String, metaName: String): String? {
        val re = Regex("""<meta\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        for (m in re.findAll(xml)) {
            val attrs = m.groupValues[1]
            if (fastAttr(attrs, "name").equals(metaName, ignoreCase = true)) {
                return fastAttr(attrs, "content")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun extractTagInnerText(xml: String, tag: String): String? {
        val re = Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.find(xml)?.groupValues?.get(1)?.let { stripTags(it).trim() }?.takeIf { it.isNotEmpty() }
    }

    private fun extractFirstHref(html: String): String? =
        Regex("""\bhref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)

    private fun stripTags(html: String): String =
        html.replace(Regex("""<[^>]+>"""), " ").replace(Regex("""\s+"""), " ")

    private fun splitHref(raw: String): Pair<String, String?> {
        val hash = raw.indexOf('#')
        return if (hash >= 0) {
            raw.substring(0, hash).trim() to raw.substring(hash + 1).trim().takeIf { it.isNotEmpty() }
        } else {
            raw.trim() to null
        }
    }

    private fun parentDir(path: String): String {
        val norm = normalizePath(path)
        val idx = norm.lastIndexOf('/')
        return if (idx >= 0) norm.substring(0, idx + 1) else ""
    }

    private fun resolvePath(baseDir: String, relative: String): String {
        val clean = relative.replace('\\', '/').removePrefix("./")
        val combined = if (clean.startsWith("/")) clean.removePrefix("/") else "$baseDir$clean"
        val parts = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun normalizePath(path: String): String = path.replace('\\', '/').trimStart('/')

    private fun extOf(path: String): String = path.substringAfterLast('.', "").lowercase()

    private fun readEntryText(zip: ZipFile, path: String): String? {
        val norm = normalizePath(path)
        val entry = zip.getEntry(norm)
            ?: zip.entries().asSequence().firstOrNull { normalizePath(it.name).equals(norm, ignoreCase = true) }
            ?: return null
        return zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun fastAttr(attrs: String, name: String): String? {
        val re = Regex("""\b${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
        val m = re.find(attrs) ?: return null
        return (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
    }
}
