package com.holos.reader.epub

import java.net.URLDecoder
import java.util.zip.ZipFile
import kotlin.math.roundToLong

/**
 * Pure-JVM EPUB 3 Media Overlays (SMIL 3.0) parser, clock parser, and spine-occurrence resolver (#207).
 *
 * Resolves:
 *   OPF `<item media-overlay="..."/>` -> SMIL `<seq>`/`<par>` -> local `<audio src clipBegin clipEnd>`
 *   -> `<text src="chapter.xhtml#fragment">` in the active spine occurrence.
 */
object SmilClockParser {
    private val RE_FULL_OR_PARTIAL = Regex("""^(\d+):(\d{1,2})(?::(\d{1,2}(?:\.\d+)?))?$""")
    private val RE_TIMECOUNT = Regex("""^(\d+(?:\.\d+)?)(ms|s|min|h)?$""", RegexOption.IGNORE_CASE)

    /**
     * Parses EPUB 3 Media Overlays SMIL clock values into milliseconds:
     * - Full clock value: `hh:mm:ss(.fff)` (e.g., `0:01:23.450`)
     * - Partial clock value: `mm:ss(.fff)` (e.g., `01:23.5`)
     * - Timecount value: `12.5s`, `500ms`, `2min`, `1h`, or bare numeric seconds `12.5`
     */
    fun parseMs(raw: String?): Long? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.startsWith("-")) return null

        val clockMatch = RE_FULL_OR_PARTIAL.matchEntire(trimmed)
        if (clockMatch != null) {
            val g1 = clockMatch.groupValues[1].toLongOrNull() ?: return null
            val g2 = clockMatch.groupValues[2].toDoubleOrNull() ?: return null
            val g3Raw = clockMatch.groupValues[3]
            return if (g3Raw.isNotEmpty()) {
                val secs = g3Raw.toDoubleOrNull() ?: return null
                if (g2 >= 60.0 || secs >= 60.0) return null
                ((g1 * 3600.0 + g2 * 60.0 + secs) * 1000.0).roundToLong()
            } else {
                // mm:ss(.fff)
                val secMatch = trimmed.substringAfter(':')
                val secs = secMatch.toDoubleOrNull() ?: return null
                if (secs >= 60.0) return null
                ((g1 * 60.0 + secs) * 1000.0).roundToLong()
            }
        }

        // Also accept mm:ss.fff where seconds has fractional part
        if (trimmed.count { it == ':' } == 1) {
            val parts = trimmed.split(':')
            val mins = parts[0].toLongOrNull() ?: return null
            val secs = parts[1].toDoubleOrNull() ?: return null
            if (secs < 0.0 || secs >= 60.0) return null
            return ((mins * 60.0 + secs) * 1000.0).roundToLong()
        }

        val tcMatch = RE_TIMECOUNT.matchEntire(trimmed) ?: return null
        val value = tcMatch.groupValues[1].toDoubleOrNull() ?: return null
        if (value < 0.0 || !value.isFinite()) return null
        return when (tcMatch.groupValues[2].lowercase()) {
            "ms" -> value.roundToLong()
            "s", "" -> (value * 1000.0).roundToLong()
            "min" -> (value * 60_000.0).roundToLong()
            "h" -> (value * 3_600_000.0).roundToLong()
            else -> null
        }
    }
}

data class MediaOverlayClip(
    val index: Int,
    val parId: String?,
    val textHref: String,
    val textPath: String,
    val textFragment: String?,
    val audioHref: String?,
    val audioPath: String?,
    val clipBeginMs: Long,
    val clipEndMs: Long?,
    val epubTypes: Set<String> = emptySet(),
    val isSkippable: Boolean = false,
    val escapableSeqId: String? = null,
    val escapableType: String? = null,
) {
    val durationMs: Long?
        get() = clipEndMs?.let { (it - clipBeginMs).coerceAtLeast(0L) }

    val hasAudio: Boolean
        get() = !audioPath.isNullOrBlank()
}

data class ResolvedClipTarget(
    val clipIndex: Int,
    val spineIndex: Int,
    val blockIndex: Int,
    val startOffset: Int,
    val endOffset: Int,
    val matchedFragment: String?,
)

data class MediaOverlayDocument(
    val smilPath: String,
    val spineIndex: Int,
    val spineHref: String,
    val clips: List<MediaOverlayClip>,
    val declaredDurationMs: Long? = null,
    val activeClass: String? = null,
    val narrator: String? = null,
) {
    val estimatedTotalDurationMs: Long
        get() = declaredDurationMs ?: clips.fold(0L) { acc, c ->
            acc + (c.durationMs ?: 0L)
        }
}

data class MediaOverlayPackageInfo(
    val overlaysBySpineIndex: Map<Int, String> = emptyMap(),
    val overlayIdsBySpineIndex: Map<Int, String> = emptyMap(),
    val durationsMsByOverlayId: Map<String, Long> = emptyMap(),
    val totalDurationMs: Long? = null,
    val activeClass: String? = null,
    val playbackActiveClass: String? = null,
    val narrator: String? = null,
) {
    val hasAnyOverlay: Boolean get() = overlaysBySpineIndex.isNotEmpty()
}

object EpubMediaOverlayParser {
    val SKIPPABLE_TYPES: Set<String> = setOf(
        "footnote",
        "endnote",
        "rearnote",
        "note",
        "pagebreak",
        "sidebar",
        "annotation",
        "marginalia",
        "help",
        "practice",
    )

    val ESCAPABLE_TYPES: Set<String> = setOf(
        "footnote",
        "endnote",
        "rearnote",
        "note",
        "sidebar",
        "table",
        "table-row",
        "table-cell",
        "list",
        "list-item",
        "figure",
        "bibliography",
        "glossary",
        "index",
        "toc",
    )

    private val RE_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)

    /**
     * Parses OPF media-overlay relationships and metadata directly from an EPUB ZIP without
     * requiring SQLite schema changes.
     */
    fun parsePackageOverlays(zip: ZipFile): MediaOverlayPackageInfo {
        val meta = runCatching { EpubStreamingParser.parsePackage(zip) }.getOrNull()
            ?: return MediaOverlayPackageInfo()
        val overlaysBySpine = LinkedHashMap<Int, String>()
        val overlayIdsBySpine = LinkedHashMap<Int, String>()
        for (item in meta.spine) {
            val href = item.mediaOverlayHref?.takeIf { it.isNotBlank() }
            if (href != null) {
                overlaysBySpine[item.index] = href
                item.mediaOverlayId?.let { overlayIdsBySpine[item.index] = it }
            }
        }
        val opfPath = meta.diagnostics.selectedRootfile
        val opfXml = opfPath.takeIf { it.isNotBlank() }?.let { readZipEntryText(zip, it) }.orEmpty()
        val durationsByOverlayId = LinkedHashMap<String, Long>()
        var totalDurationMs: Long? = null
        var activeClass: String? = null
        var playbackActiveClass: String? = null
        var narrator: String? = null

        if (opfXml.isNotEmpty()) {
            val metaEnd = opfXml.indexOf("</metadata>", ignoreCase = true)
                .let { if (it > 0) it + 11 else minOf(opfXml.length, 65536) }
            val metaChunk = RE_COMMENT.replace(opfXml.substring(0, metaEnd), "")
            scanMetaTags(metaChunk) { attrs, body ->
                val prop = fastAttr(attrs, "property")?.trim()?.lowercase() ?: return@scanMetaTags
                val refines = fastAttr(attrs, "refines")?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() }
                val value = body.trim()
                if (value.isEmpty()) return@scanMetaTags
                when (prop) {
                    "media:duration" -> {
                        val ms = SmilClockParser.parseMs(value)
                        if (ms != null) {
                            if (refines != null) durationsByOverlayId[refines] = ms
                            else totalDurationMs = ms
                        }
                    }
                    "media:active-class" -> if (activeClass == null) activeClass = value
                    "media:playback-active-class" -> if (playbackActiveClass == null) playbackActiveClass = value
                    "media:narrator" -> if (narrator == null) narrator = value
                }
            }
        }

        return MediaOverlayPackageInfo(
            overlaysBySpineIndex = overlaysBySpine,
            overlayIdsBySpineIndex = overlayIdsBySpine,
            durationsMsByOverlayId = durationsByOverlayId,
            totalDurationMs = totalDurationMs,
            activeClass = activeClass,
            playbackActiveClass = playbackActiveClass,
            narrator = narrator,
        )
    }

    /**
     * Loads and parses the SMIL overlay for a specific spine occurrence from an EPUB ZIP.
     */
    fun loadOverlayForSpine(
        zip: ZipFile,
        packageInfo: MediaOverlayPackageInfo,
        spineIndex: Int,
        spineHref: String,
    ): MediaOverlayDocument? {
        val smilPath = packageInfo.overlaysBySpineIndex[spineIndex] ?: return null
        val smilXml = readZipEntryText(zip, smilPath) ?: return null
        val overlayId = packageInfo.overlayIdsBySpineIndex[spineIndex]
        return parseSmil(
            smilXml = smilXml,
            smilPath = smilPath,
            spineIndex = spineIndex,
            spineHref = spineHref,
            declaredDurationMs = overlayId?.let { packageInfo.durationsMsByOverlayId[it] },
            activeClass = packageInfo.activeClass,
            narrator = packageInfo.narrator,
        )
    }

    /**
     * Parses a SMIL 3.0 Media Overlay document into ordered [MediaOverlayClip] items.
     */
    fun parseSmil(
        smilXml: String,
        smilPath: String,
        spineIndex: Int,
        spineHref: String,
        declaredDurationMs: Long? = null,
        activeClass: String? = null,
        narrator: String? = null,
    ): MediaOverlayDocument {
        val cleanXml = RE_COMMENT.replace(smilXml, "")
        val smilDir = parentDir(smilPath)
        val clips = ArrayList<MediaOverlayClip>(64)

        data class SeqFrame(
            val id: String,
            val epubTypes: Set<String>,
            val escapableType: String?,
        )

        val seqStack = ArrayList<SeqFrame>(8)
        val nsStack = ArrayList<Map<String, String>>(8)
        var seqCounter = 0

        var inPar = false
        var parId: String? = null
        var parTypes: Set<String> = emptySet()
        var parTextHref: String? = null
        var parAudioHref: String? = null
        var parClipBeginMs: Long = 0L
        var parClipEndMs: Long? = null

        fun flushPar() {
            val rawText = parTextHref
            if (rawText != null) {
                val (rawFile, frag) = splitHrefAndFragment(rawText)
                val resolvedTextPath = normalizeZipPath(resolveRelativePath(smilDir, rawFile))
                val resolvedAudioPath = parAudioHref?.let { normalizeZipPath(resolveRelativePath(smilDir, splitHrefAndFragment(it).first)) }
                val allTypes = LinkedHashSet<String>()
                for (sf in seqStack) allTypes.addAll(sf.epubTypes)
                allTypes.addAll(parTypes)
                val skippable = allTypes.any { it in SKIPPABLE_TYPES }
                val enclosingEscapable = seqStack.lastOrNull { it.escapableType != null }
                val endMs = parClipEndMs?.takeIf { it >= parClipBeginMs }
                clips.add(
                    MediaOverlayClip(
                        index = clips.size,
                        parId = parId,
                        textHref = rawText,
                        textPath = resolvedTextPath,
                        textFragment = frag,
                        audioHref = parAudioHref,
                        audioPath = resolvedAudioPath,
                        clipBeginMs = parClipBeginMs,
                        clipEndMs = endMs,
                        epubTypes = allTypes,
                        isSkippable = skippable,
                        escapableSeqId = enclosingEscapable?.id,
                        escapableType = enclosingEscapable?.escapableType,
                    )
                )
            }
            inPar = false
            parId = null
            parTypes = emptySet()
            parTextHref = null
            parAudioHref = null
            parClipBeginMs = 0L
            parClipEndMs = null
        }

        var pos = 0
        val len = cleanXml.length
        while (pos < len) {
            val lt = cleanXml.indexOf('<', pos)
            if (lt < 0) break
            val gt = findTagEnd(cleanXml, lt + 1)
            if (gt < 0) break
            pos = gt + 1

            val rawTag = cleanXml.substring(lt + 1, gt).trim()
            if (rawTag.isEmpty() || rawTag.startsWith("?") || rawTag.startsWith("!")) continue

            val isClose = rawTag.startsWith("/")
            val selfClose = !isClose && rawTag.endsWith("/")
            val stripped = rawTag.removePrefix("/").removeSuffix("/").trim()
            val sp = stripped.indexOfFirst { it.isWhitespace() }
            val fullTagName = (if (sp >= 0) stripped.substring(0, sp) else stripped).lowercase()
            val tagName = fullTagName.substringAfter(':')
            val attrs = if (sp >= 0) stripped.substring(sp + 1) else ""

            val currentNs = if (!isClose) {
                val parent = nsStack.lastOrNull().orEmpty()
                val decls = parseXmlnsDeclarations(attrs)
                if (decls.isEmpty()) parent else parent + decls
            } else {
                nsStack.lastOrNull().orEmpty()
            }
            if (!isClose && !selfClose) {
                nsStack.add(currentNs)
            }

            when (tagName) {
                "seq", "body" -> {
                    if (!isClose && !selfClose) {
                        val types = parseEpubTypes(attrs, currentNs)
                        val seqId = fastAttr(attrs, "id")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: "seq_${++seqCounter}"
                        val escType = types.firstOrNull { it in ESCAPABLE_TYPES }
                        seqStack.add(SeqFrame(id = seqId, epubTypes = types, escapableType = escType))
                    } else if (isClose && seqStack.isNotEmpty()) {
                        seqStack.removeAt(seqStack.lastIndex)
                    }
                }
                "par" -> {
                    if (!isClose) {
                        if (inPar) flushPar()
                        inPar = true
                        parId = fastAttr(attrs, "id")?.trim()?.takeIf { it.isNotEmpty() }
                        parTypes = parseEpubTypes(attrs, currentNs)
                        if (selfClose) flushPar()
                    } else if (inPar) {
                        flushPar()
                    }
                }
                "text" -> {
                    if (inPar && !isClose) {
                        val src = fastAttr(attrs, "src")?.trim()?.takeIf { it.isNotEmpty() }
                        if (src != null) parTextHref = src
                    }
                }
                "audio" -> {
                    if (inPar && !isClose) {
                        val src = fastAttr(attrs, "src")?.trim()?.takeIf { it.isNotEmpty() }
                        if (src != null) {
                            parAudioHref = src
                            parClipBeginMs = SmilClockParser.parseMs(fastAttr(attrs, "clipBegin")) ?: 0L
                            parClipEndMs = SmilClockParser.parseMs(fastAttr(attrs, "clipEnd"))
                        }
                    }
                }
            }
            if (isClose && nsStack.isNotEmpty()) {
                nsStack.removeAt(nsStack.lastIndex)
            }
        }
        if (inPar) flushPar()

        return MediaOverlayDocument(
            smilPath = smilPath,
            spineIndex = spineIndex,
            spineHref = normalizeZipPath(spineHref),
            clips = clips,
            declaredDurationMs = declaredDurationMs,
            activeClass = activeClass,
            narrator = narrator,
        )
    }

    /**
     * Resolves a SMIL clip's text target strictly against the current spine occurrence's
     * [ParsedChapter] so repeated spine hrefs never bleed across occurrences.
     */
    fun resolveClipInChapter(
        clip: MediaOverlayClip,
        chapter: ParsedChapter,
        currentSpineIndex: Int,
        currentSpineHref: String,
    ): ResolvedClipTarget? {
        val normCurrent = normalizeZipPath(currentSpineHref)
        if (!clip.textPath.equals(normCurrent, ignoreCase = true)) {
            return null
        }
        val frag = clip.textFragment?.takeIf { it.isNotBlank() }
        if (frag != null) {
            val range = chapter.anchorRanges[frag]
                ?: chapter.anchorRanges.entries.firstOrNull { it.key.equals(frag, ignoreCase = true) }?.value
            if (range != null && range.blockIndex in chapter.blocks.indices) {
                val blkLen = chapter.blocks[range.blockIndex].text.length
                val s = range.start.coerceIn(0, blkLen)
                val e = range.end.coerceIn(s, blkLen)
                return ResolvedClipTarget(
                    clipIndex = clip.index,
                    spineIndex = currentSpineIndex,
                    blockIndex = range.blockIndex,
                    startOffset = s,
                    endOffset = e,
                    matchedFragment = frag,
                )
            }
            val blockIdx = chapter.anchorToBlock[frag]
                ?: chapter.anchorToBlock.entries.firstOrNull { it.key.equals(frag, ignoreCase = true) }?.value
                ?: chapter.blocks.indexOfFirst { it.anchorId.equals(frag, ignoreCase = true) }.takeIf { it >= 0 }
            if (blockIdx != null && blockIdx in chapter.blocks.indices) {
                val blkLen = chapter.blocks[blockIdx].text.length
                return ResolvedClipTarget(
                    clipIndex = clip.index,
                    spineIndex = currentSpineIndex,
                    blockIndex = blockIdx,
                    startOffset = 0,
                    endOffset = blkLen,
                    matchedFragment = frag,
                )
            }
            return null
        }
        // Fragmentless <text src="ch1.xhtml"/> targets the first block of the chapter.
        if (chapter.blocks.isEmpty()) return null
        return ResolvedClipTarget(
            clipIndex = clip.index,
            spineIndex = currentSpineIndex,
            blockIndex = 0,
            startOffset = 0,
            endOffset = chapter.blocks[0].text.length,
            matchedFragment = null,
        )
    }

    /**
     * Finds the next playable clip index starting at [startIndex], optionally skipping
     * skippable structures (footnotes, endnotes, pagebreaks, sidebars, etc.).
     */
    fun nextPlayableClipIndex(
        clips: List<MediaOverlayClip>,
        startIndex: Int,
        skipNotes: Boolean,
    ): Int? {
        if (clips.isEmpty()) return null
        var idx = startIndex.coerceAtLeast(0)
        while (idx < clips.size) {
            if (!skipNotes || !clips[idx].isSkippable) {
                return idx
            }
            idx++
        }
        return null
    }

    /**
     * Finds the previous playable clip index before [fromIndex], optionally skipping skippable clips.
     */
    fun previousPlayableClipIndex(
        clips: List<MediaOverlayClip>,
        fromIndex: Int,
        skipNotes: Boolean,
    ): Int? {
        if (clips.isEmpty()) return null
        var idx = (fromIndex - 1).coerceAtMost(clips.lastIndex)
        while (idx >= 0) {
            if (!skipNotes || !clips[idx].isSkippable) {
                return idx
            }
            idx--
        }
        return null
    }

    /**
     * Escapes the enclosing escapable `<seq>` (e.g. footnote, sidebar, table, list) to the first
     * clip immediately after that sequence. Returns null if the current clip is not inside an
     * escapable sequence or there are no clips after it.
     */
    fun escapeCurrentStructure(
        clips: List<MediaOverlayClip>,
        currentIndex: Int,
        skipNotes: Boolean = false,
    ): Int? {
        val current = clips.getOrNull(currentIndex) ?: return null
        val seqId = current.escapableSeqId ?: return null
        var idx = currentIndex + 1
        while (idx < clips.size && clips[idx].escapableSeqId == seqId) {
            idx++
        }
        return if (idx < clips.size) nextPlayableClipIndex(clips, idx, skipNotes) else null
    }

    /**
     * Finds the first clip targeting [blockIndex] in the current chapter.
     */
    fun findClipForBlock(
        doc: MediaOverlayDocument,
        chapter: ParsedChapter,
        blockIndex: Int,
        includeSkippable: Boolean = true,
    ): MediaOverlayClip? {
        for (clip in doc.clips) {
            if (!includeSkippable && clip.isSkippable) continue
            val target = resolveClipInChapter(clip, chapter, doc.spineIndex, doc.spineHref)
            if (target?.blockIndex == blockIndex) return clip
        }
        return null
    }

    /**
     * Finds the clip matching a specific fragment ID in the current chapter.
     */
    fun findClipForFragment(
        doc: MediaOverlayDocument,
        fragmentId: String,
    ): MediaOverlayClip? {
        val clean = fragmentId.removePrefix("#").trim()
        if (clean.isEmpty()) return null
        return doc.clips.firstOrNull { it.textFragment.equals(clean, ignoreCase = true) }
    }

    /**
     * Computes total playable duration in ms for [doc] honoring [skipNotes].
     * Uses the sum of playable clip durations when known, falling back to [MediaOverlayDocument.declaredDurationMs]
     * only when clip durations are unknown (e.g. clips with null `clipEndMs`).
     */
    /**
     * R736: Resolves per-clip playable durations using explicit clip ends, optional resolved
     * audio file durations, and a uniquely determined declared total residual (computed before
     * filtering skippable notes). Returns null entries when a clip duration remains ambiguous.
     */
    fun resolveClipDurationsMs(
        doc: MediaOverlayDocument,
        resolvedFileDurationsMs: Map<String, Long> = emptyMap(),
    ): List<Long?> {
        val raw = MutableList<Long?>(doc.clips.size) { i ->
            val clip = doc.clips[i]
            clip.durationMs ?: clip.audioPath?.let { resolvedFileDurationsMs[it] }?.let { fileDur ->
                (fileDur - clip.clipBeginMs).coerceAtLeast(0L)
            }
        }
        val unknownIndices = raw.indices.filter { raw[it] == null }
        val declared = doc.declaredDurationMs
        if (unknownIndices.size == 1 && declared != null && declared > 0L) {
            val knownSum = raw.filterNotNull().sum()
            val residual = (declared - knownSum).coerceAtLeast(0L)
            if (residual > 0L) {
                raw[unknownIndices.first()] = residual
            }
        }
        return raw
    }

    private fun isClipSkipped(
        index: Int,
        clip: MediaOverlayClip,
        skipNotes: Boolean,
        includedSkippableClipIndices: Set<Int>,
    ): Boolean = skipNotes && clip.isSkippable && index !in includedSkippableClipIndices

    fun hasUnambiguousTimeline(
        doc: MediaOverlayDocument,
        skipNotes: Boolean,
        resolvedFileDurationsMs: Map<String, Long> = emptyMap(),
        includedSkippableClipIndices: Set<Int> = emptySet(),
    ): Boolean {
        val durations = resolveClipDurationsMs(doc, resolvedFileDurationsMs)
        var hasPlayable = false
        for (i in doc.clips.indices) {
            val clip = doc.clips[i]
            if (isClipSkipped(i, clip, skipNotes, includedSkippableClipIndices)) continue
            hasPlayable = true
            if (durations[i] == null) return false
        }
        return hasPlayable
    }

    fun computePlayableDurationMs(
        doc: MediaOverlayDocument,
        skipNotes: Boolean,
        resolvedFileDurationsMs: Map<String, Long> = emptyMap(),
        includedSkippableClipIndices: Set<Int> = emptySet(),
    ): Long {
        val durations = resolveClipDurationsMs(doc, resolvedFileDurationsMs)
        var playableSum = 0L
        var hasPlayableClip = false
        for (i in doc.clips.indices) {
            val clip = doc.clips[i]
            if (isClipSkipped(i, clip, skipNotes, includedSkippableClipIndices)) continue
            hasPlayableClip = true
            playableSum += durations[i] ?: 0L
        }
        if (playableSum > 0L) return playableSum
        if (!hasPlayableClip) return 0L
        return doc.declaredDurationMs ?: 0L
    }

    /**
     * Finds the clip corresponding to an aggregate chapter timeline offset [chapterPositionMs].
     * Returns `(clip, offsetWithinClipMs)`. Targets at or beyond the playable end clamp to the
     * end of the final playable clip so forward seeks remain monotonic.
     */
    fun findClipAtChapterPositionMs(
        clips: List<MediaOverlayClip>,
        chapterPositionMs: Long,
        skipNotes: Boolean,
        resolvedDurationsMs: List<Long?>? = null,
        includedSkippableClipIndices: Set<Int> = emptySet(),
    ): Pair<MediaOverlayClip, Long>? {
        val targetMs = chapterPositionMs.coerceAtLeast(0L)
        var cursorMs = 0L
        var lastPlayable: MediaOverlayClip? = null
        var lastPlayableDur = 0L
        for (i in clips.indices) {
            val clip = clips[i]
            if (isClipSkipped(i, clip, skipNotes, includedSkippableClipIndices)) continue
            val dur = resolvedDurationsMs?.getOrNull(i) ?: clip.durationMs ?: 0L
            lastPlayable = clip
            lastPlayableDur = dur
            if (dur > 0L && targetMs < cursorMs + dur) {
                return clip to (targetMs - cursorMs).coerceIn(0L, dur)
            }
            cursorMs += dur
        }
        return lastPlayable?.let { last ->
            last to lastPlayableDur.coerceAtLeast(0L)
        }
    }

    /**
     * Computes aggregate chapter position in ms for `(clipIndex, audioPositionMs)`.
     */
    fun computeChapterPositionMs(
        clips: List<MediaOverlayClip>,
        clipIndex: Int,
        audioPositionMs: Long,
        skipNotes: Boolean,
        includedSkippableClipIndices: Set<Int> = emptySet(),
    ): Long {
        var acc = 0L
        for (i in 0 until clipIndex.coerceIn(0, clips.size)) {
            val c = clips[i]
            if (isClipSkipped(i, c, skipNotes, includedSkippableClipIndices)) continue
            acc += c.durationMs ?: 0L
        }
        val active = clips.getOrNull(clipIndex) ?: return acc
        if (isClipSkipped(clipIndex, active, skipNotes, includedSkippableClipIndices)) return acc
        val within = (audioPositionMs - active.clipBeginMs).coerceAtLeast(0L)
        val clamped = active.durationMs?.let { within.coerceAtMost(it) } ?: within
        return acc + clamped
    }

    private fun parseXmlnsDeclarations(attrs: String): Map<String, String> {
        val match = Regex("""\bxmlns:([A-Za-z_][\w.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        val out = LinkedHashMap<String, String>()
        for (m in match.findAll(attrs)) {
            val prefix = m.groupValues[1]
            val uri = m.groupValues[2].ifEmpty { m.groupValues[3] }.trim()
            out[prefix] = uri
        }
        return out
    }

    private fun parseEpubTypes(attrs: String, ns: Map<String, String> = emptyMap()): Set<String> {
        val epubOpsUri = "http://www.idpf.org/2007/ops"
        val attrMatch = Regex("""(?:^|\s)([A-Za-z_][\w.-]*:)?type\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
        val raw = attrMatch.findAll(attrs).firstOrNull { m ->
            val prefix = m.groupValues[1].removeSuffix(":")
            if (prefix.isEmpty()) true
            else {
                val bound = ns[prefix]
                if (bound != null) bound.equals(epubOpsUri, ignoreCase = true)
                else prefix.equals("epub", ignoreCase = true)
            }
        }?.let { it.groupValues[2].ifEmpty { it.groupValues[3] } } ?: return emptySet()
        return raw.trim()
            .split(Regex("""\s+"""))
            .map { it.lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun splitHrefAndFragment(rawHref: String): Pair<String, String?> =
        EpubStreamingParser.splitRawHref(rawHref)

    private fun parentDir(path: String): String {
        val norm = normalizeZipPath(path)
        val idx = norm.lastIndexOf('/')
        return if (idx >= 0) norm.substring(0, idx + 1) else ""
    }

    private fun resolveRelativePath(baseDir: String, relative: String): String {
        val cleanRel = relative.replace('\\', '/').removePrefix("./")
        val combined = if (cleanRel.startsWith("/")) cleanRel.removePrefix("/") else "$baseDir$cleanRel"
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

    private fun normalizeZipPath(path: String): String =
        path.replace('\\', '/').trimStart('/')

    private fun readZipEntryText(zip: ZipFile, path: String): String? {
        val norm = normalizeZipPath(path)
        val entry = zip.getEntry(norm)
            ?: zip.entries().asSequence().firstOrNull { it.name.equals(norm, ignoreCase = true) }
            ?: return null
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        return decodeXmlBytes(bytes)
    }

    internal fun decodeXmlBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun findTagEnd(xml: String, from: Int): Int {
        var i = from
        var quote = '\u0000'
        while (i < xml.length) {
            val c = xml[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return i
            }
            i++
        }
        return -1
    }

    private fun fastAttr(attrs: String, name: String): String? {
        var i = 0
        val len = attrs.length
        while (i < len) {
            while (i < len && attrs[i].isWhitespace()) i++
            val nameStart = i
            while (i < len && !attrs[i].isWhitespace() && attrs[i] != '=' && attrs[i] != '/') i++
            val attrName = attrs.substring(nameStart, i)
            while (i < len && attrs[i].isWhitespace()) i++
            if (i >= len || attrs[i] != '=') {
                continue
            }
            i++ // skip '='
            while (i < len && attrs[i].isWhitespace()) i++
            if (i >= len) break
            val value: String
            val q = attrs[i]
            if (q == '"' || q == '\'') {
                i++
                val vStart = i
                val vEnd = attrs.indexOf(q, vStart).let { if (it >= 0) it else len }
                value = attrs.substring(vStart, vEnd)
                i = (vEnd + 1).coerceAtMost(len)
            } else {
                val vStart = i
                while (i < len && !attrs[i].isWhitespace()) i++
                value = attrs.substring(vStart, i)
            }
            if (attrName.equals(name, ignoreCase = true)) {
                return value
            }
        }
        return null
    }

    private inline fun scanMetaTags(xml: String, onMeta: (attrs: String, body: String) -> Unit) {
        var pos = 0
        while (pos < xml.length) {
            val open = xml.indexOf("<meta", pos, ignoreCase = true)
            if (open < 0) break
            val nextCh = xml.getOrNull(open + 5)
            if (nextCh != null && !nextCh.isWhitespace() && nextCh != '>' && nextCh != '/') {
                pos = open + 5
                continue
            }
            val gt = findTagEnd(xml, open + 5)
            if (gt < 0) break
            val rawOpen = xml.substring(open + 5, gt).trim()
            val selfClosing = rawOpen.endsWith("/")
            val attrs = rawOpen.removeSuffix("/").trim()
            if (selfClosing) {
                onMeta(attrs, "")
                pos = gt + 1
            } else {
                val close = xml.indexOf("</meta>", gt + 1, ignoreCase = true)
                if (close < 0) {
                    pos = gt + 1
                    continue
                }
                val body = xml.substring(gt + 1, close)
                onMeta(attrs, body)
                pos = close + 7
            }
        }
    }
}
