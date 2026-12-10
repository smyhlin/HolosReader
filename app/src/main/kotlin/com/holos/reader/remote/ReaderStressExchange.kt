package com.holos.reader.remote

import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal const val CONTEXTUAL_STRESS_FP32_PROFILE = "uk-contextual-stress-fp32-v1"
internal const val MAX_STRESS_RESPONSE_BYTES = 32 * 1024
internal const val MAX_STRESS_SEGMENT_UTF8_BYTES = 4096
private const val MAX_STRESS_SEGMENT_POINTS = 2000

/** The exact authenticated server profile for protected-slot FP32 inference. */
internal data class ReaderContextualStressProfile(val name: String, val recipe: String) {
    init {
        require(name == CONTEXTUAL_STRESS_FP32_PROFILE)
        require(recipe.matches(Regex("[0-9a-f]{64}")))
    }

    fun encode(): String = "$name:$recipe"

    fun verify(capabilities: ReaderCapabilities) {
        if (capabilities.contextualStress != this) {
            throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE)
        }
    }

    companion object {
        fun decode(value: String?): ReaderContextualStressProfile? = runCatching {
            val fields = requireNotNull(value).split(':')
            require(fields.size == 2)
            ReaderContextualStressProfile(fields[0], fields[1])
        }.getOrNull()
    }
}

internal fun contextualPronunciationRevision(revision: String?, stress: ReaderContextualStressProfile?): String? =
    if (stress == null) revision else stressSha {
        frame("holos-reader-contextual-stress-cache-v1")
        frame(revision.orEmpty())
        frame(stress.encode())
    }

internal class ReaderStressExchange private constructor(
    private val snapshot: PreparedStressSnapshot,
    private val profile: String,
    private val projection: String,
    private val request: ByteArray,
    private val slots: List<ProjectedStressSlot>,
) {
    fun body(): ByteArray = request.copyOf()

    fun acceptDecisions(bytes: ByteArray): List<PreparedStressBatchChoice> {
        require(bytes.size <= MAX_STRESS_RESPONSE_BYTES)
        val response = BoundedJson(bytes.decodeToString(throwOnInvalidSequence = true)).read()
        require(response.keys == setOf("version", "profile", "textMode", "snapshotSha256", "projectionSha256",
            "requestSha256", "decisionsSha256", "decisions"))
        val requestDigest = request.digest()
        require(response["version"] == 1.toBigDecimal() && response["profile"] == profile &&
            response["textMode"] == READER_PREPARED_TEXT_MODE && response["snapshotSha256"] == snapshot.digest &&
            response["projectionSha256"] == projection && response["requestSha256"] == requestDigest)
        val rows = response["decisions"] as? List<*> ?: throw IllegalArgumentException("Missing decisions")
        require(rows.size == slots.size)
        val decisions = rows.mapIndexed { index, raw ->
            val slot = slots[index].address
            val row = raw as? Map<*, *> ?: throw IllegalArgumentException("Invalid decision")
            require(row.keys == setOf("segmentIndex", "byteStart", "byteEnd", "replacement"))
            require(row["segmentIndex"] == slot.segment.toBigDecimal() &&
                row["byteStart"] == slot.byteStart.toBigDecimal() && row["byteEnd"] == slot.byteEnd.toBigDecimal())
            val replacement = row["replacement"]
            require(replacement == null || replacement is String)
            PreparedStressBatchChoice(slots[index].original, replacement as String?)
        }
        val decisionsSha = stressSha {
            frame("holos-reader-prepared-stress-decisions-v1")
            identity(snapshot.digest, profile)
            write(projection.digestBytes())
            write(requestDigest.digestBytes())
            writeInt(decisions.size)
            for ((index, decision) in decisions.withIndex()) {
                val replacement = decision.replacement
                position(slots[index].address)
                writeByte(if (replacement == null) 0 else 1)
                if (replacement != null) frame(replacement)
            }
        }
        require(response["decisionsSha256"] == decisionsSha)
        return decisions
    }

    fun accept(bytes: ByteArray): List<PreparedStressOutputSegment> {
        val decisions = acceptDecisions(bytes)
        val result = snapshot.validateBatch(snapshot.digest, decisions) as? PreparedStressBatchResult.Accepted
            ?: throw IllegalArgumentException("Unauthorized stress decision")
        return result.segments
    }

    companion object {
        internal const val MAX_SLOTS_PER_REQUEST = 32
        internal const val MAX_SEGMENTS_PER_REQUEST = 16
        internal const val MAX_REQUEST_BYTES = 64 * 1024

        /**
         * A wire segment keeps its original index, but only one of its windows can appear per request.
         * Every request binds the exact projected text and offsets to the same full snapshot digest.
         */
        fun createBatches(snapshot: PreparedStressSnapshot, profile: String): List<ReaderStressExchange> {
            val slots = projectSlots(snapshot)
            val batches = ArrayList<ReaderStressExchange>()

            fun appendBatch(start: Int, end: Int) {
                val batch = buildBatch(snapshot, profile, slots.subList(start, end))
                if (batch.request.size <= MAX_REQUEST_BYTES) {
                    batches.add(batch)
                } else {
                    require(end - start > 1)
                    val middle = (start + end) ushr 1
                    appendBatch(start, middle)
                    appendBatch(middle, end)
                }
            }

            var start = 0
            while (start < slots.size) {
                var end = start + 1
                var distinctSegments = 1
                while (end < slots.size && end - start < MAX_SLOTS_PER_REQUEST) {
                    val prev = slots[end - 1].window
                    val next = slots[end].window
                    if (prev !== next) {
                        if (prev.segment == next.segment || distinctSegments == MAX_SEGMENTS_PER_REQUEST) break
                        distinctSegments++
                    }
                    end++
                }
                appendBatch(start, end)
                start = end
            }
            return batches
        }

        private fun buildBatch(
            snapshot: PreparedStressSnapshot,
            profile: String,
            slots: List<ProjectedStressSlot>,
        ): ReaderStressExchange {
            val windows = slots.map { it.window }.distinct()
            val projection = stressSha {
                frame("holos-reader-prepared-stress-projection-v1")
                identity(snapshot.digest, profile)
                writeInt(windows.size)
                for (window in windows) {
                    writeInt(window.segment)
                    frame(window.text)
                }
                writeInt(slots.size)
                for (slot in slots) {
                    position(slot.address)
                    writeInt(slot.allowed.size)
                    slot.allowed.forEach { frame(it) }
                }
            }
            val segmentsJson = windows.joinToString(",") { window ->
                """{"segmentIndex":${window.segment},"text":${readerJsonQuote(window.text)}}"""
            }
            val slotsJson = slots.joinToString(",") { slot ->
                val (index, start, end) = slot.address
                val words = slot.allowed.joinToString(",", transform = ::readerJsonQuote)
                """{"segmentIndex":$index,"byteStart":$start,"byteEnd":$end,"allowed":[$words]}"""
            }
            val body = """{"version":1,"profile":${readerJsonQuote(profile)},"textMode":"$READER_PREPARED_TEXT_MODE","snapshotSha256":"${snapshot.digest}","projectionSha256":"$projection","segments":[$segmentsJson],"slots":[$slotsJson]}""".encodeToByteArray()
            return ReaderStressExchange(snapshot, profile, projection, body, slots)
        }
    }
}

private class StressWindow(val segment: Int, val byteStart: Int, val byteEnd: Int, val text: String)

private class ProjectedStressSlot(
    val original: PreparedStressSlot,
    val window: StressWindow,
    val allowed: List<String>,
) {
    val address = original.copy(
        byteStart = original.byteStart - window.byteStart,
        byteEnd = original.byteEnd - window.byteStart,
    )
}

private fun projectSlots(snapshot: PreparedStressSnapshot): List<ProjectedStressSlot> = buildList {
    var segment = -1
    var window: StressWindow? = null
    var projection: StressProjection? = null
    for (slot in snapshot.eligibleSlots) {
        if (segment != slot.segment) {
            segment = slot.segment
            projection = StressProjection(segment, snapshot.segments[segment].text)
            window = null
        }
        val current = window?.takeIf { slot.byteEnd <= it.byteEnd } ?: projection!!.window(slot).also { window = it }
        val allowed = snapshot.allowedVariants(slot)
        require(allowed.size in 2..8 && allowed.all { it.encodeToByteArray().size <= 64 })
        add(ProjectedStressSlot(slot, current, allowed))
    }
}

private class StressProjection(private val segment: Int, private val text: String) {
    private val bytes = text.encodeToByteArray()
    private val boundaries =
        if (bytes.size <= MAX_STRESS_SEGMENT_UTF8_BYTES && text.codePointCount(0, text.length) <= MAX_STRESS_SEGMENT_POINTS) {
            emptyList()
        } else {
            projectionBoundaries(text)
        }

    fun window(slot: PreparedStressSlot): StressWindow {
        if (boundaries.isEmpty()) return StressWindow(segment, 0, bytes.size, text)
        val wordStart = boundaries[boundaries.lowerBound { it.bytes > slot.byteStart } - 1]
        val wordEnd = boundaries[boundaries.lowerBound { it.bytes >= slot.byteEnd }]
        if (!fits(wordEnd.bytes - wordStart.bytes, wordEnd.points - wordStart.points)) {
            // The trace still identifies a complete Ukrainian word within the oversized mixed-script token.
            // Omit the surrounding token instead of cutting an arbitrary fragment of it.
            val tail = bytes.decodeToString(slot.byteEnd, wordEnd.bytes, throwOnInvalidSequence = true)
            val marks = leadingMarks.find(tail)?.value.orEmpty()
            val end = slot.byteEnd + marks.encodeToByteArray().size
            val word = bytes.decodeToString(slot.byteStart, end, throwOnInvalidSequence = true)
            require(fits(end - slot.byteStart, word.codePointCount(0, word.length)))
            return StressWindow(segment, slot.byteStart, end, word)
        }

        // Reserve roughly half the window for right-hand context, but keep a long lexical unit intact.
        val minBytes = maxOf(wordEnd.bytes - MAX_STRESS_SEGMENT_UTF8_BYTES,
            wordStart.bytes - MAX_STRESS_SEGMENT_UTF8_BYTES / 2)
        val minPoints = maxOf(wordEnd.points - MAX_STRESS_SEGMENT_POINTS,
            wordStart.points - MAX_STRESS_SEGMENT_POINTS / 2)
        val start = boundaries[boundaries.lowerBound { it.bytes >= minBytes && it.points >= minPoints }]
        val end = boundaries[boundaries.lowerBound { !fits(it.bytes - start.bytes, it.points - start.points) } - 1]
        return StressWindow(segment, start.bytes, end.bytes, text.substring(start.index, end.index))
    }
}

private fun fits(bytes: Int, points: Int): Boolean =
    bytes <= MAX_STRESS_SEGMENT_UTF8_BYTES && points <= MAX_STRESS_SEGMENT_POINTS

private val projectionSeparators = Regex("""(?:[\s\p{Z}]+|[!?;:…。！？；：])\p{M}*""")
private val leadingMarks = Regex("""^\p{M}+""")

private data class ProjectionBoundary(val index: Int, val bytes: Int, val points: Int)

private fun projectionBoundaries(text: String): List<ProjectionBoundary> = buildList {
    var index = 0
    var bytes = 0
    var points = 0
    add(ProjectionBoundary(0, 0, 0))

    fun markBoundary(end: Int) {
        if (end == index) return
        while (index < end) {
            val cp = text.codePointAt(index)
            index += Character.charCount(cp)
            bytes += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            points++
        }
        add(ProjectionBoundary(index, bytes, points))
    }

    for (separator in projectionSeparators.findAll(text)) {
        markBoundary(separator.range.first)
        markBoundary(separator.range.last + 1)
    }
    markBoundary(text.length)
}

private inline fun List<ProjectionBoundary>.lowerBound(predicate: (ProjectionBoundary) -> Boolean): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (predicate(this[mid])) hi = mid else lo = mid + 1
    }
    return lo
}

private fun DataOutputStream.frame(value: String) {
    val bytes = value.encodeToByteArray()
    writeInt(bytes.size)
    write(bytes)
}

private fun DataOutputStream.position(slot: PreparedStressSlot) {
    writeInt(slot.segment)
    writeInt(slot.byteStart)
    writeInt(slot.byteEnd)
}

private fun DataOutputStream.identity(snapshot: String, profile: String) {
    writeInt(1)
    frame(profile)
    frame(READER_PREPARED_TEXT_MODE)
    write(snapshot.digestBytes())
}

private fun stressSha(transcript: DataOutputStream.() -> Unit): String =
    ByteArrayOutputStream().also { DataOutputStream(it).use(transcript) }.toByteArray().digest()

private fun ByteArray.digest(): String = MessageDigest.getInstance("SHA-256").digest(this).readerHex()

private fun String.digestBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
