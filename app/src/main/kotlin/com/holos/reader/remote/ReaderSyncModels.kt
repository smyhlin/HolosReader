package com.holos.reader.remote

import com.holos.reader.epub.PublicationLocator
import com.holos.reader.util.BoundedJson
import java.io.IOException
import java.text.Normalizer
import java.util.Locale

internal data class ReaderSyncCapability(
    val version: Int = 1,
    val endpoint: String = "/v1/sync",
    val ownerScope: String = "deployment-owner-v1",
    val maxEventsPerBatch: Int = 64,
    val maxRequestBytes: Int = 262144,
    val ownerId: String? = null,
) {
    fun encode(): String = if (ownerId.isNullOrBlank()) {
        "$version|$endpoint|$ownerScope|$maxEventsPerBatch|$maxRequestBytes"
    } else {
        "$version|$endpoint|$ownerScope|$maxEventsPerBatch|$maxRequestBytes|$ownerId"
    }

    companion object {
        fun decode(raw: String?): ReaderSyncCapability? {
            val parts = raw?.split('|') ?: return null
            if (parts.size != 5 && parts.size != 6) return null
            val v = parts[0].toIntOrNull() ?: return null
            val maxEv = parts[3].toIntOrNull() ?: return null
            val maxBytes = parts[4].toIntOrNull() ?: return null
            if (v != 1 || parts[1].isBlank() || parts[2].isBlank() || maxEv !in 1..256 || maxBytes < 1024) return null
            val ownerId = parts.getOrNull(5)?.takeIf { it.isNotBlank() }
            if (parts[2] == "multi-owner-v1" && ownerId == null) return null
            return ReaderSyncCapability(v, parts[1], parts[2], maxEv, maxBytes, ownerId)
        }
    }
}

enum class SyncEntityType(val wire: String) {
    POSITION("position"),
    BOOKMARK("bookmark"),
    ANNOTATION("annotation");

    companion object {
        fun fromWire(value: String?): SyncEntityType? = entries.firstOrNull { it.wire == value }
    }
}

enum class SyncOp(val wire: String) {
    UPSERT("upsert"),
    DELETE("delete");

    companion object {
        fun fromWire(value: String?): SyncOp? = entries.firstOrNull { it.wire == value }
    }
}

enum class SyncConflictResolution {
    KEEP_REMOTE,
    KEEP_LOCAL_AS_NEW_REVISION,
    KEEP_BOTH,
}

data class SyncOutboxEvent(
    val eventId: String,
    val entityType: SyncEntityType,
    val syncId: String,
    val bookId: String,
    val bookSha256: String?,
    val editionGroupId: String,
    val baseRevision: Long,
    val op: SyncOp,
    val payloadJson: String,
    val clientUpdatedAtMs: Long,
    val createdAtMs: Long = clientUpdatedAtMs,
    val destinationScope: String = "default",
    val submitted: Boolean = false,
)

data class SyncPushResultItem(
    val eventId: String,
    val entityType: SyncEntityType,
    val syncId: String,
    val status: String, // "applied", "duplicate", "conflict"
    val serverSeq: Long,
    val revision: Long,
    val serverEntityJson: String? = null,
)

data class SyncPushResponse(
    val latestSeq: Long,
    val results: List<SyncPushResultItem>,
)

data class SyncRemoteEvent(
    val serverSeq: Long,
    val eventId: String,
    val deviceId: String,
    val deviceLabel: String,
    val entityType: SyncEntityType,
    val syncId: String,
    val bookSha256: String?,
    val editionGroupId: String,
    val op: SyncOp,
    val revision: Long,
    val clientUpdatedAtMs: Long,
    val serverReceivedAtMs: Long,
    val payloadJson: String,
)

data class SyncPullResponse(
    val since: Long,
    val latestSeq: Long,
    val hasMore: Boolean,
    val events: List<SyncRemoteEvent>,
)

data class SyncStatusResponse(
    val apiVersion: Int,
    val ownerId: String,
    val latestSeq: Long,
    val generation: Long,
    val positions: Int,
    val bookmarks: Int,
    val annotations: Int,
    val tombstones: Int,
)

data class SyncConflictRecord(
    val id: Long = 0L,
    val entityType: SyncEntityType,
    val syncId: String,
    val bookId: String,
    val localJson: String,
    val remoteJson: String,
    val remoteDeviceLabel: String = "",
    val remoteUpdatedAtMs: Long = 0L,
    val serverRevision: Long = 0L,
    val resolved: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val destinationScope: String = "default",
    val blocksPush: Boolean = false,
) {
    internal fun matchesDestination(activeScope: String?): Boolean =
        destinationScope.isNotBlank() && destinationScope != "default" && destinationScope == activeScope

    val hasConfirmedRemoteAbsence: Boolean
        get() = blocksPush && serverRevision == 0L && remoteJson == CONFIRMED_ABSENCE

    internal companion object {
        const val CONFIRMED_ABSENCE = "{\"absent\":true}"
    }
}

class SyncPayloadTooLargeException(
    val payloadBytes: Int,
    val maxBytes: Int = SyncWireCodec.MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES,
) : IllegalArgumentException("Sync payload ($payloadBytes UTF-8 bytes) exceeds server limit ($maxBytes bytes)")

data class SyncPositionConflictDisplayInfo(
    val resolvedSpineIndex: Int,
    val resolvedBlockIndex: Int,
    val isDifferentEdition: Boolean,
)

data class SyncAnnotationConflictView(
    val conflict: SyncConflictRecord,
    val localOp: SyncOp,
    val remoteDeleted: Boolean,
    val hasRemoteVersion: Boolean,
    val localNoteText: String,
    val remoteNoteText: String,
    val localQuote: String,
    val remoteQuote: String,
    val localColorHex: String,
    val remoteColorHex: String,
    val remoteDeviceLabel: String,
    val availableResolutions: List<SyncConflictResolution>,
)

object SyncConflictPresentation {
    /**
     * Filters unresolved sync conflicts for UI review (#582).
     * - When [bookId] is non-null (book-scoped annotation dialog), returns only note conflicts for that book.
     * - When [bookId] is null (global sync review), includes actionable reading-position conflicts
     *   alongside annotations and push-blocking conflicts, deduplicated to the latest unresolved
     *   entry per `(entityType, syncId, destinationScope)` so superseded cards are never shown.
     */
    fun filterReviewableConflicts(
        conflicts: List<SyncConflictRecord>,
        bookId: String? = null,
        currentPositionRevision: ((bookId: String, syncId: String, scope: String) -> Long)? = null,
    ): List<SyncConflictRecord> {
        val eligible = conflicts.filter { conflict ->
            val include = if (bookId == null) {
                conflict.entityType == SyncEntityType.ANNOTATION ||
                    conflict.entityType == SyncEntityType.POSITION ||
                    conflict.blocksPush
            } else {
                conflict.entityType == SyncEntityType.ANNOTATION && conflict.bookId == bookId
            }
            if (!include) return@filter false
            // R837: Exclude non-blocking POSITION conflicts superseded by a newer applied revision.
            if (conflict.entityType == SyncEntityType.POSITION &&
                !conflict.blocksPush &&
                currentPositionRevision != null &&
                conflict.serverRevision < currentPositionRevision(conflict.bookId, conflict.syncId, conflict.destinationScope)
            ) {
                return@filter false
            }
            true
        }
        val latestIdByKey = HashMap<Triple<SyncEntityType, String, String>, Long>()
        for (c in eligible) {
            val key = Triple(c.entityType, c.syncId, c.destinationScope)
            val prev = latestIdByKey[key]
            if (prev == null || c.id >= prev) latestIdByKey[key] = c.id
        }
        return eligible.filter { c ->
            latestIdByKey[Triple(c.entityType, c.syncId, c.destinationScope)] == c.id
        }
    }

    /** R836: Formats the verified local destination of a reading-position conflict. */
    fun formatPositionRemoteDisplay(
        info: SyncPositionConflictDisplayInfo,
        isUkrainian: Boolean,
    ): String {
        val chapter = info.resolvedSpineIndex + 1
        val block = info.resolvedBlockIndex + 1
        val base = if (isUkrainian) "Розділ $chapter, блок $block" else "Chapter $chapter, block $block"
        if (!info.isDifferentEdition) return base
        val note = if (isUkrainian) "(зіставлено з іншого видання)" else "(matched from another edition)"
        return "$base\n$note"
    }

    @Suppress("UNCHECKED_CAST")
    fun describeAnnotationConflict(conflict: SyncConflictRecord): SyncAnnotationConflictView {
        val localMap = SyncWireCodec.parseJsonObject(conflict.localJson) ?: emptyMap()
        val localOp = SyncOp.fromWire(localMap["op"] as? String) ?: SyncOp.UPSERT
        val localPayload = (localMap["payload"] as? Map<String, Any?>) ?: localMap

        val remoteMap = SyncWireCodec.parseJsonObject(conflict.remoteJson) ?: emptyMap()
        val remoteDeleted = remoteMap["deleted"] == true
        val remotePayload = remoteMap["payload"] as? Map<String, Any?>
        val hasRemoteVersion = remotePayload != null && (remoteDeleted ||
            (remoteMap["deleted"] == false && (remotePayload["noteText"] is String || remotePayload["quote"] is String)))

        val resolutions = buildList {
            if (hasRemoteVersion) add(SyncConflictResolution.KEEP_REMOTE)
            add(SyncConflictResolution.KEEP_LOCAL_AS_NEW_REVISION)
            if (hasRemoteVersion && localOp == SyncOp.UPSERT) {
                add(SyncConflictResolution.KEEP_BOTH)
            }
        }
        return SyncAnnotationConflictView(
            conflict = conflict,
            localOp = localOp,
            remoteDeleted = remoteDeleted,
            hasRemoteVersion = hasRemoteVersion,
            localNoteText = (localPayload["noteText"] as? String).orEmpty(),
            remoteNoteText = (remotePayload?.get("noteText") as? String).orEmpty(),
            localQuote = (localPayload["quote"] as? String).orEmpty(),
            remoteQuote = (remotePayload?.get("quote") as? String).orEmpty(),
            localColorHex = (localPayload["colorHex"] as? String).orEmpty(),
            remoteColorHex = (remotePayload?.get("colorHex") as? String).orEmpty(),
            remoteDeviceLabel = conflict.remoteDeviceLabel,
            availableResolutions = resolutions,
        )
    }
}

internal class SyncDestinationChanged : IOException("Sync destination is no longer approved")

sealed class SyncRunResult {
    data object Disabled : SyncRunResult()
    data class Synced(
        val pushed: Int,
        val applied: Int,
        val duplicates: Int,
        val conflicts: Int,
        val pulled: Int,
        val latestSeq: Long,
    ) : SyncRunResult()
    data class RecoveryRequired(val reason: String) : SyncRunResult()

    /** The server refused writes at its storage limit, but the pull finished. */
    data class WriteBlocked(val pulled: Int, val conflicts: Int, val latestSeq: Long) : SyncRunResult()

    data class Offline(
        val reason: String,
        val pulled: Int = 0,
        val conflicts: Int = 0,
        val latestSeq: Long = 0L,
    ) : SyncRunResult()
}

object SyncWireCodec {

    const val MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES = 32_768
    private const val MAX_EDITION_GROUP_UTF8_BYTES = 256
    private const val MAX_DEVICE_LABEL_UTF8_BYTES = 128
    private val SAFE_ASCII_ID_RE = Regex("^[a-zA-Z0-9._:-]{1,110}$")

    fun truncateUtf16Safe(value: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (value.length <= maxChars) return value
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(value[end - 1])) {
            end--
        }
        return value.substring(0, end)
    }

    fun isPayloadWithinServerLimit(payloadJson: String): Boolean =
        payloadJson.toByteArray(Charsets.UTF_8).size <= MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES
    private fun sha256Hex(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    /**
     * Builds a stable edition group ID strictly within the 256-byte UTF-8 sync wire limit (#370, #484).
     * Metadata without literal `|` keeps the legacy `work:<title>|<author>` format; metadata
     * containing `|` uses length-prefixed `work2:<tLen>:<title>|<aLen>:<author>` so title/author
     * boundaries never collide, and oversized strings truncate on a safe boundary with a SHA-256 suffix.
     */
    internal fun hasControlChars(value: String): Boolean =
        value.any { it < ' ' || it == '\u007F' }

    private fun stripControlChars(value: String): String =
        buildString(value.length) {
            for (ch in value) {
                if (ch < ' ' || ch == '\u007F') append(' ') else append(ch)
            }
        }.trim().replace(Regex("\\s+"), " ")

    /**
     * R824: Sanitizes a persisted non-printable editionGroupId into a collision-resistant
     * printable identifier within the 256-byte UTF-8 sync wire limit.
     */
    internal fun sanitizePersistedEditionGroupId(raw: String): String {
        if (!hasControlChars(raw)) return raw
        val cleaned = stripControlChars(raw)
        val suffix = "#ctl:" + sha256Hex(raw).take(12)
        val budget = MAX_EDITION_GROUP_UTF8_BYTES - suffix.length
        return cleaned.substring(0, utf8PrefixEnd(cleaned, budget)) + suffix
    }

    fun editionGroupId(title: String, author: String): String {
        val normTitle = Normalizer.normalize(title, Normalizer.Form.NFC)
            .trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        val normAuthor = Normalizer.normalize(author, Normalizer.Form.NFC)
            .trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        return formatBoundedEditionGroupId(normTitle, normAuthor)
    }

    internal fun legacyUnnormalizedEditionGroupId(title: String, author: String): String {
        val normTitle = title.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        val normAuthor = author.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        return formatBoundedEditionGroupId(normTitle, normAuthor)
    }

    internal fun editionGroupIdMatches(title: String, author: String, incomingEditionGroupId: String): Boolean {
        if (incomingEditionGroupId.isBlank()) return false
        val canonical = editionGroupId(title, author)
        if (incomingEditionGroupId == canonical) return true
        if (incomingEditionGroupId == legacyUnnormalizedEditionGroupId(title, author)) return true
        val parsedWork2 = parseWork2Fields(incomingEditionGroupId)
        if (parsedWork2 != null) {
            return editionGroupId(parsedWork2.first, parsedWork2.second) == canonical
        }
        val normalizedIncoming = Normalizer.normalize(incomingEditionGroupId, Normalizer.Form.NFC)
        return normalizedIncoming == canonical
    }

    /**
     * R682: Parses `work2:<tLen>:<title>|<aLen>:<author>` using original UTF-16 counts before normalization.
     * Rejects truncated counts, missing delimiters, or trailing garbage without guessing.
     */
    private fun parseWork2Fields(raw: String): Pair<String, String>? {
        if (!raw.startsWith("work2:")) return null
        val tColon = raw.indexOf(':', 6)
        if (tColon <= 6) return null
        val tLenStr = raw.substring(6, tColon)
        if (tLenStr.any { it !in '0'..'9' }) return null
        val tLen = tLenStr.toIntOrNull() ?: return null
        val tStart = tColon + 1
        val tEnd = tStart + tLen
        if (tEnd >= raw.length || raw[tEnd] != '|') return null
        val aColon = raw.indexOf(':', tEnd + 1)
        if (aColon <= tEnd + 1) return null
        val aLenStr = raw.substring(tEnd + 1, aColon)
        if (aLenStr.any { it !in '0'..'9' }) return null
        val aLen = aLenStr.toIntOrNull() ?: return null
        val aStart = aColon + 1
        val aEnd = aStart + aLen
        if (aEnd != raw.length) return null
        return raw.substring(tStart, tEnd) to raw.substring(aStart, aEnd)
    }

    private fun formatBoundedEditionGroupId(normTitle: String, normAuthor: String): String {
        val rawFull = if ('|' in normTitle || '|' in normAuthor) {
            "work2:${normTitle.length}:$normTitle|${normAuthor.length}:$normAuthor"
        } else {
            "work:$normTitle|$normAuthor"
        }
        if (hasControlChars(rawFull)) {
            val cleanTitle = stripControlChars(normTitle)
            val cleanAuthor = stripControlChars(normAuthor)
            val cleanFull = if ('|' in cleanTitle || '|' in cleanAuthor) {
                "work2:${cleanTitle.length}:$cleanTitle|${cleanAuthor.length}:$cleanAuthor"
            } else {
                "work:$cleanTitle|$cleanAuthor"
            }
            val ctlSuffix = "#ctl:" + sha256Hex(rawFull).take(12)
            val budget = MAX_EDITION_GROUP_UTF8_BYTES - ctlSuffix.length
            return cleanFull.substring(0, utf8PrefixEnd(cleanFull, budget)) + ctlSuffix
        }
        if (utf8PrefixEnd(rawFull, MAX_EDITION_GROUP_UTF8_BYTES) == rawFull.length) return rawFull
        val hashSuffix = "#" + sha256Hex(rawFull).take(16)
        val budget = MAX_EDITION_GROUP_UTF8_BYTES - hashSuffix.length
        return rawFull.substring(0, utf8PrefixEnd(rawFull, budget)) + hashSuffix
    }

    private fun utf8PrefixEnd(value: String, budget: Int): Int {
        var remaining = budget
        var end = 0
        while (end < value.length) {
            val cp = value.codePointAt(end)
            remaining -= when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (remaining < 0) break
            end += Character.charCount(cp)
        }
        return end
    }

    private fun printableDeviceLabel(label: String): String {
        val prefix = label.substring(0, utf8PrefixEnd(label, MAX_DEVICE_LABEL_UTF8_BYTES))
        if (prefix.none { it < ' ' || it == '\u007f' }) return prefix
        return buildString(prefix.length) {
            for (ch in prefix) append(if (ch < ' ' || ch == '\u007f') ' ' else ch)
        }
    }

    /**
     * Builds a collision-resistant position sync ID (#368).
     * Pure-ASCII legacy IDs keep the exact `pos:<editionGroupId>` format; non-ASCII (e.g. Ukrainian)
     * or oversized IDs use `pos:sha256:<32-hex>` so distinct Cyrillic titles never collide.
     */
    fun positionSyncId(editionGroupId: String): String {
        if (SAFE_ASCII_ID_RE.matches(editionGroupId)) {
            return "pos:$editionGroupId"
        }
        return "pos:sha256:${sha256Hex(editionGroupId).take(32)}"
    }

    fun jsonStr(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    fun encodeAny(value: Any?): String = when (value) {
        null -> "null"
        is String -> jsonStr(value)
        is Boolean -> if (value) "true" else "false"
        is Number -> value.toString()
        is Map<*, *> -> buildString {
            append('{')
            var first = true
            for ((k, v) in value) {
                if (!first) append(',')
                first = false
                append(jsonStr(k.toString())).append(':').append(encodeAny(v))
            }
            append('}')
        }
        is List<*> -> buildString {
            append('[')
            value.forEachIndexed { idx, item ->
                if (idx > 0) append(',')
                append(encodeAny(item))
            }
            append(']')
        }
        else -> jsonStr(value.toString())
    }

    fun encodePositionPayload(
        spineIndex: Int,
        blockIndex: Int,
        locatorJson: String?,
    ): String = buildString(256) {
        append("{\"spineIndex\":").append(spineIndex)
        append(",\"blockIndex\":").append(blockIndex)
        if (!locatorJson.isNullOrBlank()) append(",\"locatorJson\":").append(jsonStr(locatorJson))
        append('}')
    }

    fun encodeBookmarkPayload(
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locatorJson: String?,
    ): String = buildString(256) {
        append("{\"chapterIndex\":").append(chapterIndex)
        append(",\"blockIndex\":").append(blockIndex)
        append(",\"excerpt\":").append(jsonStr(com.holos.reader.epub.PublicationLocatorResolver.safePrefix(excerpt, 256)))
        if (!locatorJson.isNullOrBlank()) append(",\"locatorJson\":").append(jsonStr(locatorJson))
        append('}')
    }

    /**
     * Encodes a bookmark payload for the sync wire while preserving the full local locator in SQLite.
     * If the final UTF-8 JSON exceeds [MAX_SYNC_EVENT_PAYLOAD_UTF8_BYTES], retries once without the
     * optional HTML fragment (`anchorId`) so quote/context coordinates can still sync (#691).
     */
    fun encodeBookmarkPayloadForWire(
        chapterIndex: Int,
        blockIndex: Int,
        excerpt: String,
        locator: PublicationLocator?,
    ): String {
        val full = encodeBookmarkPayload(chapterIndex, blockIndex, excerpt, locator?.toJson())
        if (isPayloadWithinServerLimit(full)) return full
        if (locator != null && !locator.anchorId.isNullOrEmpty()) {
            return encodeBookmarkPayload(
                chapterIndex,
                blockIndex,
                excerpt,
                locator.copy(anchorId = null).toJson(),
            )
        }
        return full
    }

    fun encodeAnnotationPayload(
        kind: String,
        colorHex: String,
        noteText: String,
        quote: String,
        spineIndex: Int,
        blockIndex: Int,
        startOffset: Int,
        endOffset: Int,
        locatorJson: String?,
        createdAtMs: Long? = null,
    ): String = buildString(384) {
        append("{\"kind\":").append(jsonStr(kind))
        append(",\"colorHex\":").append(jsonStr(colorHex))
        append(",\"noteText\":").append(jsonStr(noteText))
        append(",\"quote\":").append(jsonStr(truncateUtf16Safe(quote, 512)))
        append(",\"spineIndex\":").append(spineIndex)
        append(",\"blockIndex\":").append(blockIndex)
        append(",\"startOffset\":").append(startOffset)
        append(",\"endOffset\":").append(endOffset)
        if (!locatorJson.isNullOrBlank()) append(",\"locatorJson\":").append(jsonStr(locatorJson))
        if (createdAtMs != null && createdAtMs > 0L) append(",\"createdAtMs\":").append(createdAtMs)
        append('}')
    }

    fun encodePushBatch(
        deviceId: String,
        deviceLabel: String,
        events: List<SyncOutboxEvent>,
    ): String = buildString(512) {
        append(pushBatchPrefix(deviceId, deviceLabel))
        events.forEachIndexed { idx, ev ->
            if (idx > 0) append(',')
            append(encodePushEvent(ev))
        }
        append("]}")
    }

    internal fun pushBatchPrefix(deviceId: String, deviceLabel: String): String =
        "{\"deviceId\":${jsonStr(deviceId)},\"deviceLabel\":${jsonStr(printableDeviceLabel(deviceLabel))},\"events\":["

    internal fun encodePushEvent(ev: SyncOutboxEvent): String = buildString {
        append("{\"eventId\":").append(jsonStr(ev.eventId))
        append(",\"entityType\":").append(jsonStr(ev.entityType.wire))
        append(",\"syncId\":").append(jsonStr(ev.syncId))
        if (!ev.bookSha256.isNullOrBlank()) append(",\"bookSha256\":").append(jsonStr(ev.bookSha256))
        append(",\"editionGroupId\":").append(jsonStr(ev.editionGroupId))
        append(",\"baseRevision\":").append(ev.baseRevision)
        append(",\"op\":").append(jsonStr(ev.op.wire))
        append(",\"clientUpdatedAtMs\":").append(ev.clientUpdatedAtMs)
        append(",\"payload\":").append(ev.payloadJson.ifBlank { "{}" })
        append('}')
    }

    fun parseJsonObject(raw: String): Map<String, Any?>? =
        runCatching { BoundedJson(raw).read() }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    fun parsePushResponse(raw: String): SyncPushResponse {
        val root = parseJsonObject(raw) ?: error("Invalid sync push response")
        val latestSeq = (root["latestSeq"] as? Number)?.toLong() ?: 0L
        val rawResults = root["results"] as? List<*> ?: emptyList<Any>()
        val results = rawResults.mapNotNull { item ->
            val m = item as? Map<String, Any?> ?: return@mapNotNull null
            val eventId = m["eventId"] as? String ?: return@mapNotNull null
            val entityType = SyncEntityType.fromWire(m["entityType"] as? String) ?: return@mapNotNull null
            val syncId = m["syncId"] as? String ?: return@mapNotNull null
            val status = m["status"] as? String ?: return@mapNotNull null
            val serverSeq = (m["serverSeq"] as? Number)?.toLong() ?: 0L
            val revision = (m["revision"] as? Number)?.toLong() ?: 0L
            val serverEntity = (m["serverEntity"] as? Map<*, *>)?.let { encodeAny(it) }
            SyncPushResultItem(eventId, entityType, syncId, status, serverSeq, revision, serverEntity)
        }
        return SyncPushResponse(latestSeq, results)
    }

    @Suppress("UNCHECKED_CAST")
    fun parsePullResponse(raw: String): SyncPullResponse {
        val root = parseJsonObject(raw) ?: error("Invalid sync pull response")
        val since = (root["since"] as? Number)?.toLong() ?: 0L
        val latestSeq = (root["latestSeq"] as? Number)?.toLong() ?: 0L
        val hasMore = root["hasMore"] as? Boolean ?: false
        val rawEvents = root["events"] as? List<*> ?: emptyList<Any>()
        val events = rawEvents.mapNotNull { item ->
            val m = item as? Map<String, Any?> ?: return@mapNotNull null
            val serverSeq = (m["serverSeq"] as? Number)?.toLong() ?: return@mapNotNull null
            val eventId = m["eventId"] as? String ?: return@mapNotNull null
            val deviceId = m["deviceId"] as? String ?: ""
            val deviceLabel = m["deviceLabel"] as? String ?: ""
            val entityType = SyncEntityType.fromWire(m["entityType"] as? String) ?: return@mapNotNull null
            val syncId = m["syncId"] as? String ?: return@mapNotNull null
            val bookSha = (m["bookSha256"] as? String)?.takeIf { it.isNotBlank() }
            val editionGroupId = m["editionGroupId"] as? String ?: ""
            val op = SyncOp.fromWire(m["op"] as? String) ?: return@mapNotNull null
            val revision = (m["revision"] as? Number)?.toLong() ?: 0L
            val clientUpdatedAtMs = (m["clientUpdatedAtMs"] as? Number)?.toLong() ?: 0L
            val serverReceivedAtMs = (m["serverReceivedAtMs"] as? Number)?.toLong() ?: 0L
            val payload = (m["payload"] as? Map<*, *>)?.let { encodeAny(it) } ?: "{}"
            SyncRemoteEvent(
                serverSeq, eventId, deviceId, deviceLabel, entityType, syncId,
                bookSha, editionGroupId, op, revision, clientUpdatedAtMs, serverReceivedAtMs, payload,
            )
        }
        return SyncPullResponse(since, latestSeq, hasMore, events)
    }

    @Suppress("UNCHECKED_CAST")
    fun parseStatusResponse(raw: String): SyncStatusResponse {
        val root = parseJsonObject(raw) ?: error("Invalid sync status response")
        val counts = root["entityCounts"] as? Map<String, Any?> ?: emptyMap()
        return SyncStatusResponse(
            apiVersion = (root["apiVersion"] as? Number)?.toInt() ?: 1,
            ownerId = root["ownerId"] as? String ?: "",
            latestSeq = (root["latestSeq"] as? Number)?.toLong() ?: 0L,
            generation = (root["generation"] as? Number)?.toLong() ?: 0L,
            positions = (counts["positions"] as? Number)?.toInt() ?: 0,
            bookmarks = (counts["bookmarks"] as? Number)?.toInt() ?: 0,
            annotations = (counts["annotations"] as? Number)?.toInt() ?: 0,
            tombstones = (counts["tombstones"] as? Number)?.toInt() ?: 0,
        )
    }
}

data class AnnotationEditBaseline(
    val annotation: com.holos.reader.epub.BookAnnotation,
    val syncId: String?,
    val baseRevision: Long,
    val destinationScope: String?,
)

enum class AnnotationEditConflictReason {
    CONCURRENT_TEXT_EDIT,
    CONCURRENT_COLOR_EDIT,
    REMOTE_DELETED,
    STALE_DELETE,
}

sealed class AnnotationEditResult {
    data class Saved(
        val annotation: com.holos.reader.epub.BookAnnotation,
        val mergedRemoteChanges: Boolean = false,
        val outboxEvent: SyncOutboxEvent? = null,
        val payloadTooLargeBytes: Int? = null,
    ) : AnnotationEditResult()

    data class Deleted(val outboxEvent: SyncOutboxEvent? = null) : AnnotationEditResult()

    data class Conflict(
        val reason: AnnotationEditConflictReason,
        val currentAnnotation: com.holos.reader.epub.BookAnnotation?,
        val currentRevision: Long,
        val conflictId: Long? = null,
        val draftColorHex: String? = null,
        val draftNoteText: String? = null,
    ) : AnnotationEditResult()
}
