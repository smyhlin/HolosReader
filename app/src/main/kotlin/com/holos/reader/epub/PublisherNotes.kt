package com.holos.reader.epub

/**
 * Narrow EPUB 3 publisher noteref & footnote/endnote extraction (#181, #209).
 * Supports safe preview/jump with broken-fragment handling and non-duplicating TTS queue control.
 */
data class PublisherNoteRef(
    val label: String,
    val targetFragment: String,
    val backlinkId: String? = null,
)

data class PublisherNoteTarget(
    val id: String,
    val text: String,
    val backlinkFragment: String? = null,
)

object PublisherNoteExtractor {
    private val RE_NOTEREF = Regex(
        """<a\b([^>]*\bepub:type\s*=\s*["'][^"']*\bnoteref\b[^"']*["'][^>]*)>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_EPUB2_SUP_NOTEREF = Regex(
        """<sup\b[^>]*>\s*<a\b([^>]*)>(.*?)</a>\s*</sup>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_ASIDE_NOTE = Regex(
        """<aside\b([^>]*\bepub:type\s*=\s*["'][^"']*\b(?:footnote|endnote|rearnote)\b[^"']*["'][^>]*)>(.*?)</aside>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_EPUB2_BLOCK_NOTE = Regex(
        """<(div|p)\b([^>]*\bclass\s*=\s*["'][^"']*\b(?:footnote|endnote|rearnote)\b[^"']*["'][^>]*)>(.*?)</\1>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_ATTR_HREF = Regex("""\bhref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val RE_ATTR_ID = Regex("""\bid\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val RE_STRIP_TAGS = Regex("<[^>]+>")

    fun extractNoteRefs(xhtml: String): List<PublisherNoteRef> {
        val out = ArrayList<PublisherNoteRef>()
        val seenTargets = HashSet<String>()
        for (m in RE_NOTEREF.findAll(xhtml)) {
            val attrs = m.groupValues[1]
            val href = RE_ATTR_HREF.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
            val frag = href.substringAfter('#', "").trim()
            if (frag.isEmpty()) continue
            val label = RE_STRIP_TAGS.replace(m.groupValues[2], "").trim().ifEmpty { frag }
            val backId = RE_ATTR_ID.find(attrs)?.groupValues?.get(1)?.trim()
            if (seenTargets.add("$frag|$label")) {
                out.add(PublisherNoteRef(label = label, targetFragment = frag, backlinkId = backId))
            }
        }
        for (m in RE_EPUB2_SUP_NOTEREF.findAll(xhtml)) {
            val attrs = m.groupValues[1]
            val href = RE_ATTR_HREF.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
            val frag = href.substringAfter('#', "").trim()
            if (frag.isEmpty()) continue
            val label = RE_STRIP_TAGS.replace(m.groupValues[2], "").trim().ifEmpty { frag }
            val backId = RE_ATTR_ID.find(attrs)?.groupValues?.get(1)?.trim()
            if (seenTargets.add("$frag|$label")) {
                out.add(PublisherNoteRef(label = label, targetFragment = frag, backlinkId = backId))
            }
        }
        return out
    }

    fun extractNoteTargets(xhtml: String): Map<String, PublisherNoteTarget> {
        val out = LinkedHashMap<String, PublisherNoteTarget>()
        for (m in RE_ASIDE_NOTE.findAll(xhtml)) {
            val attrs = m.groupValues[1]
            val id = RE_ATTR_ID.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
            val inner = m.groupValues[2]
            val backHref = RE_ATTR_HREF.find(inner)?.groupValues?.get(1)?.substringAfter('#', "")?.takeIf { it.isNotBlank() }
            val plain = RE_STRIP_TAGS.replace(inner, " ").replace(Regex("\\s+"), " ").trim()
            if (plain.isNotEmpty()) {
                out[id] = PublisherNoteTarget(id = id, text = plain, backlinkFragment = backHref)
            }
        }
        for (m in RE_EPUB2_BLOCK_NOTE.findAll(xhtml)) {
            val attrs = m.groupValues[2]
            val id = RE_ATTR_ID.find(attrs)?.groupValues?.get(1)?.trim() ?: continue
            if (out.containsKey(id)) continue
            val inner = m.groupValues[3]
            val backHref = RE_ATTR_HREF.find(inner)?.groupValues?.get(1)?.substringAfter('#', "")?.takeIf { it.isNotBlank() }
            val plain = RE_STRIP_TAGS.replace(inner, " ").replace(Regex("\\s+"), " ").trim()
            if (plain.isNotEmpty()) {
                out[id] = PublisherNoteTarget(id = id, text = plain, backlinkFragment = backHref)
            }
        }
        return out
    }

    fun resolveNote(ref: PublisherNoteRef, targets: Map<String, PublisherNoteTarget>): PublisherNoteTarget? =
        targets[ref.targetFragment]

    /** Filters inline footnotes from normal TTS narration unless the chapter is a dedicated notes page. */
    fun filterSpeakableBlocks(blocks: List<ReaderBlock>, includeFootnotesInQueue: Boolean = false): List<ReaderBlock> {
        if (includeFootnotesInQueue) return blocks.filter { it.isSpeakable }
        val nonFootnoteSpeakable = blocks.filter { it.isSpeakable && it.type != BlockType.FOOTNOTE }
        return if (nonFootnoteSpeakable.isNotEmpty()) nonFootnoteSpeakable else blocks.filter { it.isSpeakable }
    }
}
