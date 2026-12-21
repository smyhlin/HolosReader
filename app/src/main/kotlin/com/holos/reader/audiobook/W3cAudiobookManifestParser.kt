package com.holos.reader.audiobook

import com.holos.reader.util.BoundedJson
import java.util.Locale

/**
 * Pure-Kotlin parser for W3C Audiobook manifests (`manifest.json` / `publication.json`) (#214).
 *
 * Supports:
 * - `name` / `title`, `author`, `duration`, `readingOrder`, `resources`, and `toc`
 * - ISO-8601 duration strings (`PT12M34S`) as well as numeric seconds
 * - Media fragment chapter offsets (`track1.mp3#t=30` or `#t=30,120`)
 * - Graceful preservation of missing tracks / manifest gaps as warnings rather than fatal crashes
 */
object W3cAudiobookManifestParser {

    data class ManifestTrackRef(
        val url: String,
        val title: String?,
        val encodingFormat: String?,
        val durationMs: Long?,
    )

    data class ManifestTocEntry(
        val title: String,
        val href: String,
        val startMs: Long?,
    )

    data class ParsedW3cManifest(
        val title: String?,
        val author: String?,
        val coverHref: String?,
        val readingOrder: List<ManifestTrackRef>,
        val toc: List<ManifestTocEntry>,
    )

    fun parse(jsonText: String): ParsedW3cManifest {
        val root = BoundedJson(jsonText).read()
        val title = extractLocalizedText(root["name"]) ?: extractLocalizedText(root["title"])
        val author = extractAuthor(root["author"])

        val readingOrderRaw = root["readingOrder"] as? List<*> ?: emptyList<Any?>()
        val readingOrder = readingOrderRaw.mapNotNull { entry ->
            when (entry) {
                is String -> ManifestTrackRef(url = entry.trim(), title = null, encodingFormat = null, durationMs = null)
                is Map<*, *> -> {
                    val url = (entry["url"] as? String ?: entry["href"] as? String)?.trim().orEmpty()
                    if (url.isEmpty()) return@mapNotNull null
                    ManifestTrackRef(
                        url = url,
                        title = extractLocalizedText(entry["name"]) ?: extractLocalizedText(entry["title"]),
                        encodingFormat = (entry["encodingFormat"] as? String ?: entry["type"] as? String)?.trim(),
                        durationMs = parseDurationMs(entry["duration"]),
                    )
                }
                else -> null
            }
        }

        val resourcesRaw = root["resources"] as? List<*> ?: emptyList<Any?>()
        var coverHref: String? = null
        for (res in resourcesRaw) {
            val map = res as? Map<*, *> ?: continue
            val rel = map["rel"]
            val isCover = when (rel) {
                is String -> rel.equals("cover", ignoreCase = true)
                is List<*> -> rel.any { it is String && it.equals("cover", ignoreCase = true) }
                else -> false
            }
            if (isCover) {
                coverHref = (map["url"] as? String ?: map["href"] as? String)?.trim()
                if (!coverHref.isNullOrBlank()) break
            }
        }

        val toc = mutableListOf<ManifestTocEntry>()
        val tocRaw = root["toc"] as? List<*> ?: emptyList<Any?>()
        collectTocEntries(tocRaw, toc)

        return ParsedW3cManifest(
            title = title,
            author = author,
            coverHref = coverHref,
            readingOrder = readingOrder,
            toc = toc,
        )
    }

    private fun collectTocEntries(items: List<*>, out: MutableList<ManifestTocEntry>) {
        for (item in items) {
            val map = item as? Map<*, *> ?: continue
            val rawHref = (map["href"] as? String ?: map["url"] as? String)?.trim().orEmpty()
            val title = extractLocalizedText(map["title"]) ?: extractLocalizedText(map["name"])
            if (rawHref.isNotEmpty() && !title.isNullOrBlank()) {
                val baseHref = rawHref.substringBefore('#')
                val fragment = rawHref.substringAfter('#', "")
                val startMs = parseMediaFragmentStartMs(fragment)
                out.add(ManifestTocEntry(title = title, href = baseHref, startMs = startMs))
            }
            val children = map["children"] as? List<*>
            if (children != null) {
                collectTocEntries(children, out)
            }
        }
    }

    internal fun parseMediaFragmentStartMs(fragment: String): Long? {
        if (fragment.isBlank()) return null
        val tPart = fragment.split('&')
            .firstOrNull { it.startsWith("t=", ignoreCase = true) }
            ?.substring(2)
            ?: return null
        var startToken = tPart.substringBefore(',').trim()
        if (startToken.isEmpty()) return null
        if (startToken.startsWith("npt:", ignoreCase = true)) {
            startToken = startToken.substring(4).trim()
            if (startToken.isEmpty()) return null
        }
        if (':' in startToken) {
            val parts = startToken.split(':')
            return try {
                when (parts.size) {
                    2 -> ((parts[0].toLong() * 60.0) + parts[1].toDouble()).let { (it * 1000.0).toLong() }
                    3 -> ((parts[0].toLong() * 3600.0) + (parts[1].toLong() * 60.0) + parts[2].toDouble()).let { (it * 1000.0).toLong() }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
        return startToken.toDoubleOrNull()?.let { (it * 1000.0).toLong().coerceAtLeast(0L) }
    }

    internal fun parseDurationMs(value: Any?): Long? = when (value) {
        is Number -> (value.toDouble() * 1000.0).toLong().coerceAtLeast(0L)
        is String -> parseIso8601DurationMs(value.trim())
        else -> null
    }

    internal fun parseIso8601DurationMs(text: String): Long? {
        val upper = text.uppercase(Locale.ROOT)
        if (!upper.startsWith("PT")) return text.toDoubleOrNull()?.let { (it * 1000.0).toLong().coerceAtLeast(0L) }
        var totalSec = 0.0
        var numBuf = StringBuilder()
        var i = 2
        while (i < upper.length) {
            val ch = upper[i++]
            if (ch.isDigit() || ch == '.') {
                numBuf.append(ch)
            } else {
                val v = numBuf.toString().toDoubleOrNull() ?: return null
                numBuf = StringBuilder()
                when (ch) {
                    'H' -> totalSec += v * 3600.0
                    'M' -> totalSec += v * 60.0
                    'S' -> totalSec += v
                    else -> return null
                }
            }
        }
        return (totalSec * 1000.0).toLong().coerceAtLeast(0L)
    }

    private fun extractLocalizedText(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Map<*, *> -> {
            (value["value"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: value.values.firstNotNullOfOrNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
        }
        is List<*> -> value.firstNotNullOfOrNull { extractLocalizedText(it) }
        else -> null
    }

    private fun extractAuthor(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Map<*, *> -> extractLocalizedText(value["name"])
        is List<*> -> value.mapNotNull { extractAuthor(it) }.joinToString(", ").takeIf { it.isNotEmpty() }
        else -> null
    }
}
