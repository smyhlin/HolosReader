package com.holos.reader.audiobook

import com.holos.reader.util.BoundedJson
import java.util.Locale

/**
 * Authored audiobook models, timeline math, and pure-Kotlin JSON serialization (#214).
 *
 * Authored chapter timestamps are strictly in milliseconds (`startMs`, `endMs`,
 * `globalStartMs`, `globalEndMs`) and are never mixed with generated TTS `AudioTrack`
 * sample frames or `OfflineAudioCache` `.wav.idx`/`.wav.ready` structures.
 */
enum class AudiobookOriginKind(val wireValue: String) {
    /** Purchased, personal, or independently authored audiobook (M4B/MP3/W3C). */
    AUTHORED_AUDIOBOOK("authored_audiobook"),

    /** M4B exported by HolosReader's own narration exporter (#224/#285) carrying `holos_audio_kind=generated_tts`. */
    EXPORTED_GENERATED_TTS("exported_generated_tts");

    companion object {
        fun fromWire(value: String?): AudiobookOriginKind =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: AUTHORED_AUDIOBOOK
    }
}

enum class AudiobookSourceFormat(val wireValue: String) {
    M4B("m4b"),
    MP3("mp3"),
    W3C_AUDIOBOOK_ZIP("w3c_audiobook_zip"),
    ZIP_AUDIOBOOK("zip_audiobook");

    companion object {
        fun fromWire(value: String?): AudiobookSourceFormat =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: M4B
    }
}

enum class AudiobookChapterSource(val wireValue: String) {
    M4B_CHPL("m4b_chpl"),
    ID3_CHAP("id3_chap"),
    W3C_TOC("w3c_toc"),
    W3C_READING_ORDER("w3c_reading_order"),
    TRACK_FALLBACK("track_fallback"),
    SINGLE_FILE_FALLBACK("single_file_fallback");

    companion object {
        fun fromWire(value: String?): AudiobookChapterSource =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: SINGLE_FILE_FALLBACK
    }
}

data class AudiobookTrack(
    val index: Int,
    val zipEntryPath: String,
    val fileName: String,
    val mediaType: String,
    val durationMs: Long,
    val missing: Boolean = false,
    val title: String = "",
)

data class AudiobookChapter(
    val index: Int,
    val title: String,
    val trackIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val globalStartMs: Long,
    val globalEndMs: Long,
    val source: AudiobookChapterSource,
    val missingTrack: Boolean = false,
)

data class AudiobookManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val publicationKind: String = PUBLICATION_KIND,
    val originAudioKind: AudiobookOriginKind = AudiobookOriginKind.AUTHORED_AUDIOBOOK,
    val sourceFormat: AudiobookSourceFormat = AudiobookSourceFormat.M4B,
    val title: String,
    val author: String,
    val album: String = "",
    val comment: String = "",
    val encoder: String = "",
    val totalDurationMs: Long,
    val hasEmbeddedChapters: Boolean,
    val metadataWarnings: List<String> = emptyList(),
    val freeformTags: Map<String, String> = emptyMap(),
    val tracks: List<AudiobookTrack>,
    val chapters: List<AudiobookChapter>,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val PUBLICATION_KIND = "local_authored_audiobook"
        const val MANIFEST_ENTRY_PATH = "META-INF/holos-audiobook.json"
    }
}

data class AudiobookPlaybackState(
    val bookId: String,
    val globalPositionMs: Long,
    val chapterIndex: Int,
    val trackIndex: Int,
    val playbackSpeed: Float = 1.0f,
    val updatedAtMs: Long = 0L,
    val trackLocalMs: Long = -1L,
    val completed: Boolean = false,
)

data class AudiobookBookmarkLocator(
    val trackIndex: Int,
    val chapterIndex: Int,
    val positionMs: Long,
    val chapterTitle: String,
    val trackLocalMs: Long = -1L,
)

data class ResolvedPlaybackTarget(
    val trackIndex: Int,
    val trackLocalMs: Long,
    val globalPositionMs: Long,
    val chapterIndex: Int,
    val skippedMissingTrack: Boolean = false,
)

object AudiobookTimeline {

    fun formatDurationMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun trackGlobalStarts(tracks: List<AudiobookTrack>): LongArray {
        val starts = LongArray(tracks.size)
        var acc = 0L
        for (i in tracks.indices) {
            starts[i] = acc
            acc += tracks[i].durationMs.coerceAtLeast(0L)
        }
        return starts
    }

    fun chapterIndexAtGlobalMs(chapters: List<AudiobookChapter>, globalMs: Long): Int {
        if (chapters.isEmpty()) return 0
        val clamped = globalMs.coerceAtLeast(0L)
        var match = 0
        for (i in chapters.indices) {
            if (clamped >= chapters[i].globalStartMs) {
                match = i
            } else {
                break
            }
        }
        return match
    }

    /**
     * Resolves the active chapter index using explicit `(trackIndex, trackLocalMs)` first so
     * multi-track books with unknown/zero durations never collapse all chapters onto the last index.
     */
    fun chapterIndexAtPosition(
        chapters: List<AudiobookChapter>,
        trackIndex: Int,
        trackLocalMs: Long,
        globalMs: Long,
    ): Int {
        if (chapters.isEmpty()) return 0
        val clampedLocal = trackLocalMs.coerceAtLeast(0L)
        var match = -1
        for (i in chapters.indices) {
            val ch = chapters[i]
            if (ch.trackIndex < trackIndex || (ch.trackIndex == trackIndex && clampedLocal >= ch.startMs)) {
                match = i
            }
        }
        if (match >= 0) return match
        return 0
    }

    /**
     * Resolves an explicit `(trackIndex, trackLocalMs)` into a playable target without collapsing
     * through ambiguous zero-duration global prefix sums. Missing tracks still follow the gap policy.
     */
    fun resolveTrackTarget(
        manifest: AudiobookManifest,
        trackIndex: Int,
        trackLocalMs: Long = 0L,
        chapterIndexHint: Int? = null,
    ): ResolvedPlaybackTarget? {
        val tracks = manifest.tracks
        if (tracks.isEmpty()) return null
        val starts = trackGlobalStarts(tracks)
        val idx = trackIndex.coerceIn(0, tracks.lastIndex)
        if (!tracks[idx].missing) {
            val localMs = trackLocalMs.coerceAtLeast(0L)
            val clampedLocal = if (tracks[idx].durationMs > 0L) {
                localMs.coerceAtMost(tracks[idx].durationMs)
            } else {
                localMs
            }
            val globalPos = starts[idx] + clampedLocal
            val chIdx = chapterIndexHint
                ?.takeIf { it in manifest.chapters.indices && manifest.chapters[it].trackIndex == idx }
                ?: chapterIndexAtPosition(manifest.chapters, idx, clampedLocal, globalPos)
            return ResolvedPlaybackTarget(
                trackIndex = idx,
                trackLocalMs = clampedLocal,
                globalPositionMs = globalPos,
                chapterIndex = chIdx,
                skippedMissingTrack = false,
            )
        }
        val nextPlayable = ((idx + 1) until tracks.size).firstOrNull { !tracks[it].missing }
        val fallbackIdx = nextPlayable
            ?: ((idx - 1) downTo 0).firstOrNull { !tracks[it].missing }
            ?: return null
        val fallbackGlobal = starts[fallbackIdx]
        val chIdx = chapterIndexAtPosition(manifest.chapters, fallbackIdx, 0L, fallbackGlobal)
        return ResolvedPlaybackTarget(
            trackIndex = fallbackIdx,
            trackLocalMs = 0L,
            globalPositionMs = fallbackGlobal,
            chapterIndex = chIdx,
            skippedMissingTrack = true,
        )
    }

    /**
     * Resolves a chapter selection directly by its unambiguous `trackIndex` and local `startMs`.
     */
    fun resolveChapterTarget(manifest: AudiobookManifest, chapterIndex: Int): ResolvedPlaybackTarget? {
        val ch = manifest.chapters.getOrNull(chapterIndex) ?: return null
        return resolveTrackTarget(
            manifest = manifest,
            trackIndex = ch.trackIndex,
            trackLocalMs = ch.startMs,
            chapterIndexHint = chapterIndex,
        )
    }

    /**
     * Resolves a desired global millisecond position into a playable `(trackIndex, trackLocalMs)`.
     * If the target falls inside a missing track (manifest gap), advances to the next playable
     * track (or falls back to the nearest earlier playable track) and marks `skippedMissingTrack = true`.
     */
    fun resolveTarget(manifest: AudiobookManifest, requestedGlobalMs: Long): ResolvedPlaybackTarget? {
        val tracks = manifest.tracks
        if (tracks.isEmpty()) return null
        val starts = trackGlobalStarts(tracks)
        val total = manifest.totalDurationMs.coerceAtLeast(
            if (tracks.isEmpty()) 0L else starts.last() + tracks.last().durationMs.coerceAtLeast(0L),
        )
        val targetMs = if (total > 0L) requestedGlobalMs.coerceIn(0L, total) else requestedGlobalMs.coerceAtLeast(0L)

        var chosenIdx = tracks.lastIndex
        for (i in tracks.indices) {
            val dur = tracks[i].durationMs.coerceAtLeast(0L)
            val end = starts[i] + dur
            if (targetMs < end || (dur == 0L && targetMs == starts[i]) || i == tracks.lastIndex) {
                chosenIdx = i
                break
            }
        }

        if (!tracks[chosenIdx].missing) {
            val localMs = (targetMs - starts[chosenIdx]).coerceAtLeast(0L)
            val clampedLocal = if (tracks[chosenIdx].durationMs > 0L) {
                localMs.coerceAtMost(tracks[chosenIdx].durationMs)
            } else {
                localMs
            }
            val globalPos = starts[chosenIdx] + clampedLocal
            val chIdx = chapterIndexAtPosition(manifest.chapters, chosenIdx, clampedLocal, globalPos)
            return ResolvedPlaybackTarget(
                trackIndex = chosenIdx,
                trackLocalMs = clampedLocal,
                globalPositionMs = globalPos,
                chapterIndex = chIdx,
                skippedMissingTrack = false,
            )
        }

        // Target track is missing (manifest gap) -> find next playable track, else previous playable track
        val nextPlayable = ((chosenIdx + 1) until tracks.size).firstOrNull { !tracks[it].missing }
        val fallbackIdx = nextPlayable
            ?: ((chosenIdx - 1) downTo 0).firstOrNull { !tracks[it].missing }
            ?: return null
        val fallbackGlobal = starts[fallbackIdx]
        val chIdx = chapterIndexAtPosition(manifest.chapters, fallbackIdx, 0L, fallbackGlobal)
        return ResolvedPlaybackTarget(
            trackIndex = fallbackIdx,
            trackLocalMs = 0L,
            globalPositionMs = fallbackGlobal,
            chapterIndex = chIdx,
            skippedMissingTrack = true,
        )
    }

    fun nextPlayableTrackIndex(tracks: List<AudiobookTrack>, afterIndex: Int): Int? =
        ((afterIndex + 1) until tracks.size).firstOrNull { !tracks[it].missing }

    fun firstPlayableTrackTarget(manifest: AudiobookManifest): ResolvedPlaybackTarget? {
        val tracks = manifest.tracks
        val firstPlayable = tracks.indexOfFirst { !it.missing }
        if (firstPlayable < 0) return null
        val starts = trackGlobalStarts(tracks)
        val globalPos = starts[firstPlayable]
        val chIdx = chapterIndexAtPosition(manifest.chapters, firstPlayable, 0L, globalPos)
        return ResolvedPlaybackTarget(
            trackIndex = firstPlayable,
            trackLocalMs = 0L,
            globalPositionMs = globalPos,
            chapterIndex = chIdx,
            skippedMissingTrack = firstPlayable > 0,
        )
    }

    fun resolveDirectionalChapterTarget(
        manifest: AudiobookManifest,
        currentChapterIndex: Int,
        direction: Int,
    ): ResolvedPlaybackTarget? {
        val chapters = manifest.chapters
        val tracks = manifest.tracks
        if (chapters.isEmpty() || tracks.isEmpty() || direction == 0) return null
        val starts = trackGlobalStarts(tracks)
        val currentCh = chapters.getOrNull(currentChapterIndex)
        val step = if (direction > 0) 1 else -1
        var skipped = false
        var idx = currentChapterIndex + step
        while (idx in chapters.indices) {
            val ch = chapters[idx]
            if (currentCh != null && ch.trackIndex == currentCh.trackIndex && ch.startMs == currentCh.startMs) {
                idx += step
                continue
            }
            val track = tracks.getOrNull(ch.trackIndex)
            if (!ch.missingTrack && track != null && !track.missing) {
                val localMs = ch.startMs.coerceAtLeast(0L).let {
                    if (track.durationMs > 0L) it.coerceAtMost(track.durationMs) else it
                }
                val globalPos = starts[ch.trackIndex] + localMs
                return ResolvedPlaybackTarget(
                    trackIndex = ch.trackIndex,
                    trackLocalMs = localMs,
                    globalPositionMs = globalPos,
                    chapterIndex = idx,
                    skippedMissingTrack = skipped,
                )
            }
            skipped = true
            idx += step
        }
        return null
    }

    fun resolveRelativeSeekTarget(
        manifest: AudiobookManifest,
        currentTrackIndex: Int,
        currentTrackLocalMs: Long,
        deltaMs: Long,
    ): ResolvedPlaybackTarget? {
        val tracks = manifest.tracks
        if (tracks.isEmpty()) return null
        val starts = trackGlobalStarts(tracks)
        val startIdx = currentTrackIndex.coerceIn(0, tracks.lastIndex)
        var skipped = false

        if (deltaMs == 0L) {
            return resolveTrackTarget(manifest, startIdx, currentTrackLocalMs)
        }

        if (deltaMs > 0L) {
            var remaining = deltaMs
            var idx = startIdx
            var local = currentTrackLocalMs.coerceAtLeast(0L)
            var lastPlayableIdx = -1
            var lastPlayableLocal = 0L
            while (idx in tracks.indices) {
                val t = tracks[idx]
                if (t.missing) {
                    skipped = true
                    idx++
                    local = 0L
                    continue
                }
                lastPlayableIdx = idx
                val dur = t.durationMs.coerceAtLeast(0L)
                if (dur <= 0L) {
                    val destLocal = local + remaining
                    val globalPos = starts[idx] + destLocal
                    val chIdx = chapterIndexAtPosition(manifest.chapters, idx, destLocal, globalPos)
                    return ResolvedPlaybackTarget(idx, destLocal, globalPos, chIdx, skipped)
                }
                val clampedLocal = local.coerceAtMost(dur)
                val avail = (dur - clampedLocal).coerceAtLeast(0L)
                if (remaining <= avail) {
                    val destLocal = clampedLocal + remaining
                    val globalPos = starts[idx] + destLocal
                    val chIdx = chapterIndexAtPosition(manifest.chapters, idx, destLocal, globalPos)
                    return ResolvedPlaybackTarget(idx, destLocal, globalPos, chIdx, skipped)
                }
                remaining -= avail
                lastPlayableLocal = dur
                idx++
                local = 0L
            }
            if (lastPlayableIdx < 0) return null
            // Never rewind on forward seek when no later playable track exists.
            val globalPos = starts[lastPlayableIdx] + lastPlayableLocal
            val chIdx = chapterIndexAtPosition(manifest.chapters, lastPlayableIdx, lastPlayableLocal, globalPos)
            return ResolvedPlaybackTarget(lastPlayableIdx, lastPlayableLocal, globalPos, chIdx, skipped)
        } else {
            var remaining = -deltaMs
            var idx = startIdx
            var local = currentTrackLocalMs.coerceAtLeast(0L)
            var firstPlayableSeen = -1
            while (idx >= 0) {
                val t = tracks[idx]
                if (t.missing) {
                    skipped = true
                    idx--
                    if (idx >= 0) local = tracks[idx].durationMs.coerceAtLeast(0L)
                    continue
                }
                val dur = t.durationMs.coerceAtLeast(0L)
                if (idx < startIdx && dur <= 0L) {
                    // Cannot compute offset from the end of a previous track with unknown duration;
                    // clamp to the start of the last playable track we had a known boundary on.
                    val anchorIdx = if (firstPlayableSeen >= 0) firstPlayableSeen else startIdx
                    val globalPos = starts[anchorIdx]
                    val chIdx = chapterIndexAtPosition(manifest.chapters, anchorIdx, 0L, globalPos)
                    return ResolvedPlaybackTarget(anchorIdx, 0L, globalPos, chIdx, skipped)
                }
                firstPlayableSeen = idx
                val clampedLocal = if (dur > 0L) local.coerceAtMost(dur) else local
                if (remaining <= clampedLocal) {
                    val destLocal = clampedLocal - remaining
                    val globalPos = starts[idx] + destLocal
                    val chIdx = chapterIndexAtPosition(manifest.chapters, idx, destLocal, globalPos)
                    return ResolvedPlaybackTarget(idx, destLocal, globalPos, chIdx, skipped)
                }
                remaining -= clampedLocal
                idx--
                if (idx >= 0) local = tracks[idx].durationMs.coerceAtLeast(0L)
            }
            if (firstPlayableSeen < 0) return null
            val globalPos = starts[firstPlayableSeen]
            val chIdx = chapterIndexAtPosition(manifest.chapters, firstPlayableSeen, 0L, globalPos)
            return ResolvedPlaybackTarget(firstPlayableSeen, 0L, globalPos, chIdx, skipped)
        }
    }

    fun toGlobalMs(tracks: List<AudiobookTrack>, trackIndex: Int, trackLocalMs: Long): Long {
        if (tracks.isEmpty()) return trackLocalMs.coerceAtLeast(0L)
        val idx = trackIndex.coerceIn(0, tracks.lastIndex)
        var acc = 0L
        for (i in 0 until idx) {
            acc += tracks[i].durationMs.coerceAtLeast(0L)
        }
        return acc + trackLocalMs.coerceAtLeast(0L)
    }
}

object AudiobookManifestJson {

    internal const val MAX_MANIFEST_JSON_VALUES = 100_000
    internal const val MAX_MANIFEST_JSON_BYTES = 4 * 1024 * 1024

    fun serialize(manifest: AudiobookManifest): String {
        val sb = StringBuilder(2048)
        sb.append("{\n")
        sb.append("  \"schemaVersion\": ").append(manifest.schemaVersion).append(",\n")
        sb.append("  \"publicationKind\": ").append(jsonStr(manifest.publicationKind)).append(",\n")
        sb.append("  \"originAudioKind\": ").append(jsonStr(manifest.originAudioKind.wireValue)).append(",\n")
        sb.append("  \"sourceFormat\": ").append(jsonStr(manifest.sourceFormat.wireValue)).append(",\n")
        sb.append("  \"title\": ").append(jsonStr(manifest.title)).append(",\n")
        sb.append("  \"author\": ").append(jsonStr(manifest.author)).append(",\n")
        sb.append("  \"album\": ").append(jsonStr(manifest.album)).append(",\n")
        sb.append("  \"comment\": ").append(jsonStr(manifest.comment)).append(",\n")
        sb.append("  \"encoder\": ").append(jsonStr(manifest.encoder)).append(",\n")
        sb.append("  \"totalDurationMs\": ").append(manifest.totalDurationMs).append(",\n")
        sb.append("  \"hasEmbeddedChapters\": ").append(manifest.hasEmbeddedChapters).append(",\n")

        sb.append("  \"metadataWarnings\": [")
        manifest.metadataWarnings.forEachIndexed { idx, w ->
            if (idx > 0) sb.append(", ")
            sb.append(jsonStr(w))
        }
        sb.append("],\n")

        sb.append("  \"freeformTags\": {")
        var firstTag = true
        for ((k, v) in manifest.freeformTags) {
            if (!firstTag) sb.append(", ")
            firstTag = false
            sb.append(jsonStr(k)).append(": ").append(jsonStr(v))
        }
        sb.append("},\n")

        sb.append("  \"tracks\": [\n")
        manifest.tracks.forEachIndexed { idx, t ->
            sb.append("    {")
                .append("\"index\": ").append(t.index)
                .append(", \"zipEntryPath\": ").append(jsonStr(t.zipEntryPath))
                .append(", \"fileName\": ").append(jsonStr(t.fileName))
                .append(", \"mediaType\": ").append(jsonStr(t.mediaType))
                .append(", \"durationMs\": ").append(t.durationMs)
                .append(", \"missing\": ").append(t.missing)
                .append(", \"title\": ").append(jsonStr(t.title))
                .append("}")
            if (idx < manifest.tracks.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ],\n")

        sb.append("  \"chapters\": [\n")
        manifest.chapters.forEachIndexed { idx, c ->
            sb.append("    {")
                .append("\"index\": ").append(c.index)
                .append(", \"title\": ").append(jsonStr(c.title))
                .append(", \"trackIndex\": ").append(c.trackIndex)
                .append(", \"startMs\": ").append(c.startMs)
                .append(", \"endMs\": ").append(c.endMs)
                .append(", \"globalStartMs\": ").append(c.globalStartMs)
                .append(", \"globalEndMs\": ").append(c.globalEndMs)
                .append(", \"source\": ").append(jsonStr(c.source.wireValue))
                .append(", \"missingTrack\": ").append(c.missingTrack)
                .append("}")
            if (idx < manifest.chapters.lastIndex) sb.append(",")
            sb.append("\n")
        }
        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    fun parse(jsonText: String): AudiobookManifest {
        require(jsonText.toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_JSON_BYTES) {
            "Audiobook manifest JSON exceeds size limit"
        }
        val root = BoundedJson(jsonText, maxValues = MAX_MANIFEST_JSON_VALUES).read()
        val schemaVersion = asLong(root["schemaVersion"])?.toInt() ?: AudiobookManifest.CURRENT_SCHEMA_VERSION
        val publicationKind = root["publicationKind"] as? String ?: AudiobookManifest.PUBLICATION_KIND
        val originKind = AudiobookOriginKind.fromWire(root["originAudioKind"] as? String)
        val sourceFormat = AudiobookSourceFormat.fromWire(root["sourceFormat"] as? String)
        val title = root["title"] as? String ?: ""
        val author = root["author"] as? String ?: ""
        val album = root["album"] as? String ?: ""
        val comment = root["comment"] as? String ?: ""
        val encoder = root["encoder"] as? String ?: ""
        val totalDurationMs = asLong(root["totalDurationMs"]) ?: 0L
        val hasEmbeddedChapters = root["hasEmbeddedChapters"] as? Boolean ?: false

        val warnings = (root["metadataWarnings"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?: emptyList()

        val freeform = LinkedHashMap<String, String>()
        (root["freeformTags"] as? Map<*, *>)?.forEach { (k, v) ->
            if (k is String && v is String) freeform[k] = v
        }

        val tracks = (root["tracks"] as? List<*>)?.mapIndexedNotNull { fallbackIdx, item ->
            val map = item as? Map<*, *> ?: return@mapIndexedNotNull null
            AudiobookTrack(
                index = asLong(map["index"])?.toInt() ?: fallbackIdx,
                zipEntryPath = map["zipEntryPath"] as? String ?: "",
                fileName = map["fileName"] as? String ?: "",
                mediaType = map["mediaType"] as? String ?: "audio/mp4",
                durationMs = asLong(map["durationMs"]) ?: 0L,
                missing = map["missing"] as? Boolean ?: false,
                title = map["title"] as? String ?: "",
            )
        } ?: emptyList()

        val chapters = (root["chapters"] as? List<*>)?.mapIndexedNotNull { fallbackIdx, item ->
            val map = item as? Map<*, *> ?: return@mapIndexedNotNull null
            AudiobookChapter(
                index = asLong(map["index"])?.toInt() ?: fallbackIdx,
                title = map["title"] as? String ?: "Chapter ${fallbackIdx + 1}",
                trackIndex = asLong(map["trackIndex"])?.toInt() ?: 0,
                startMs = asLong(map["startMs"]) ?: 0L,
                endMs = asLong(map["endMs"]) ?: 0L,
                globalStartMs = asLong(map["globalStartMs"]) ?: 0L,
                globalEndMs = asLong(map["globalEndMs"]) ?: 0L,
                source = AudiobookChapterSource.fromWire(map["source"] as? String),
                missingTrack = map["missingTrack"] as? Boolean ?: false,
            )
        } ?: emptyList()

        return AudiobookManifest(
            schemaVersion = schemaVersion,
            publicationKind = publicationKind,
            originAudioKind = originKind,
            sourceFormat = sourceFormat,
            title = title,
            author = author,
            album = album,
            comment = comment,
            encoder = encoder,
            totalDurationMs = totalDurationMs,
            hasEmbeddedChapters = hasEmbeddedChapters,
            metadataWarnings = warnings,
            freeformTags = freeform,
            tracks = tracks,
            chapters = chapters,
        )
    }

    fun serializeBookmarkLocator(locator: AudiobookBookmarkLocator): String =
        "{\"kind\":\"authored_audiobook\",\"trackIndex\":${locator.trackIndex}," +
            "\"chapterIndex\":${locator.chapterIndex},\"positionMs\":${locator.positionMs}," +
            "\"trackLocalMs\":${locator.trackLocalMs}," +
            "\"chapterTitle\":${jsonStr(locator.chapterTitle)}}"

    fun parseBookmarkLocator(jsonText: String?): AudiobookBookmarkLocator? {
        if (jsonText.isNullOrBlank()) return null
        return try {
            val root = BoundedJson(jsonText).read()
            if (root["kind"] != "authored_audiobook") return null
            AudiobookBookmarkLocator(
                trackIndex = asLong(root["trackIndex"])?.toInt() ?: 0,
                chapterIndex = asLong(root["chapterIndex"])?.toInt() ?: 0,
                positionMs = asLong(root["positionMs"]) ?: 0L,
                chapterTitle = root["chapterTitle"] as? String ?: "",
                trackLocalMs = asLong(root["trackLocalMs"]) ?: -1L,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun asLong(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        else -> null
    }

    internal fun jsonStr(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
