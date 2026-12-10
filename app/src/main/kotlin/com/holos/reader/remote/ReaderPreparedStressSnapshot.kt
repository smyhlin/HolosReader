package com.holos.reader.remote

import com.holos.reader.g2p.StressOrigin
import com.holos.reader.g2p.StressTraceSpan
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.VoiceRole
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections

internal const val MAX_STRESS_SEGMENT_UTF8_BYTES = 4096

/** Internal research acceptance only. No API request, capability, or model invocation. */
internal data class PreparedStressPart(val role: VoiceRole, val raw: String)

internal class PreparedStressSpan(
    val byteStart: Int,
    val byteEnd: Int,
    val source: StressOrigin,
    allowed: List<String>,
) {
    val allowed: List<String> = immutable(allowed)
}

internal class PreparedStressSegment(
    val partIndex: Int,
    val role: VoiceRole,
    val text: String,
    spans: List<PreparedStressSpan>,
) {
    val spans: List<PreparedStressSpan> = immutable(spans)
    // Do not expose or retain mutable caller-owned byte arrays.
    fun utf8(): ByteArray = text.encodeToByteArray()
}

internal class PreparedStressSnapshot private constructor(
    val blockId: Int,
    parts: List<PreparedStressPart>,
    segments: List<PreparedStressSegment>,
) {
    val partRoles: List<VoiceRole> = immutable(parts.map { it.role })
    val segments: List<PreparedStressSegment> = immutable(segments)
    private val candidates = buildMap {
        for ((segmentIndex, segment) in segments.withIndex()) {
            var end = 0
            val length = segment.utf8().size
            for (span in segment.spans) {
                check(span.byteStart >= end && span.byteEnd > span.byteStart && span.byteEnd <= length)
                end = span.byteEnd
                if (span.source == StressOrigin.AMBIGUOUS_AUTOMATIC) {
                    put(PreparedStressSlot(segmentIndex, span.byteStart, span.byteEnd), span)
                }
            }
        }
    }
    val eligibleSlots: List<PreparedStressSlot> = immutable(candidates.keys.toList())
    val digest: String = run {
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(value: Int) = digest.update(ByteBuffer.allocate(4).putInt(value).array())
        fun field(value: String) {
            val bytes = value.encodeToByteArray()
            field(bytes.size)
            digest.update(bytes)
        }
        field("holos-reader-prepared-stress-research-v1")
        field(blockId)
        field(parts.size)
        // Only roles and boundaries; the source text is not part of the retained snapshot.
        for (part in parts) field(part.role.name)
        field(segments.size)
        for (segment in segments) {
            field(segment.partIndex)
            field(segment.role.name)
            field(segment.text)
            field(segment.spans.size)
            for (span in segment.spans) {
                field(span.byteStart)
                field(span.byteEnd)
                field(span.source.name)
                field(span.allowed.size)
                for (accented in span.allowed) field(accented)
            }
        }
        digest.digest().readerHex()
    }

    fun validate(proposal: PreparedStressProposal): PreparedStressDecision {
        if (proposal.digest != digest) return PreparedStressDecision.Rejected
        val span = candidates[PreparedStressSlot(proposal.segment, proposal.byteStart, proposal.byteEnd)]
            ?: return PreparedStressDecision.Rejected
        val replacement = proposal.replacement ?: return PreparedStressDecision.Abstained
        val bytes = segments[proposal.segment].utf8()
        val replacementBytes = authorizedAccent(span, bytes, replacement) ?: return PreparedStressDecision.Rejected
        replacementBytes.copyInto(bytes, span.byteStart)
        return PreparedStressDecision.Applied(proposal.segment, bytes.decodeToString(throwOnInvalidSequence = true))
    }

    /**
     * All eligible slots need exactly one decision (including explicit abstentions).
     * No detached output is built or returned until the entire set is authorized.
     */
    fun validateBatch(snapshotDigest: String, choices: List<PreparedStressBatchChoice>): PreparedStressBatchResult {
        if (snapshotDigest != digest || choices.size != eligibleSlots.size) return PreparedStressBatchResult.Rejected
        val seen = HashSet<PreparedStressSlot>(candidates.size)
        val frozen = segments.map { it.utf8() }
        val edits = HashMap<PreparedStressSlot, ByteArray>()
        for ((slot, replacement) in choices) {
            // Exact membership in the disjoint, snapshot-derived index denies partial,
            // overlapping, cross-segment and otherwise unauthorized ranges, even on abstention.
            val span = candidates[slot] ?: return PreparedStressBatchResult.Rejected
            if (!seen.add(slot)) return PreparedStressBatchResult.Rejected
            if (replacement == null) continue
            edits[slot] = authorizedAccent(span, frozen[slot.segment], replacement)
                ?: return PreparedStressBatchResult.Rejected
        }
        if (seen.size != candidates.size) return PreparedStressBatchResult.Rejected
        // The accepted set is complete and unique; apply by byte order, never server ordering.
        for (slot in eligibleSlots) edits[slot]?.copyInto(frozen[slot.segment], slot.byteStart)
        return PreparedStressBatchResult.Accepted(partRoles, segments.mapIndexed { index, segment ->
            PreparedStressOutputSegment(segment.partIndex, segment.role,
                frozen[index].decodeToString(throwOnInvalidSequence = true))
        }, edits.size)
    }

    companion object {
        fun prepare(
            blockId: Int,
            parts: List<PreparedStressPart>,
            maxPoints: Int,
            stressifier: UkrainianStressifier,
        ): PreparedStressSnapshot {
            require(blockId >= 0 && maxPoints > 0)
            val source = parts.toList()
            // One frozen pronunciation snapshot across all role parts. Never call any
            // contextual resolver, even if one is already configured on the source object.
            val preparation = stressifier.withoutContextualResolver()
            val final = source.flatMapIndexed { index, part ->
                var trace = "" to emptyList<StressTraceSpan>()
                // R456: Probe stress spans first; enforce the 4096-byte contextual-stress segment cap
                // only when eligible stress slots exist so valid non-stress CJK paragraphs are never rejected.
                val rawSegments = readerNarrationSegments(part.raw, maxPoints) { normalized ->
                    preparation.stressifyWithProvenance(normalized).also { trace = it }.first
                }
                val text = if (trace.second.isNotEmpty() && rawSegments.any { it.encodeToByteArray().size > MAX_STRESS_SEGMENT_UTF8_BYTES }) {
                    readerNarrationSegments(part.raw, maxPoints, MAX_STRESS_SEGMENT_UTF8_BYTES) { normalized ->
                        preparation.stressifyWithProvenance(normalized).also { trace = it }.first
                    }
                } else {
                    rawSegments
                }
                alignPrepared(index, part.role, trace.first, trace.second, text)
            }
            return PreparedStressSnapshot(blockId, source, final)
        }
    }
}

private fun authorizedAccent(span: PreparedStressSpan, source: ByteArray, value: String): ByteArray? {
    if (value !in span.allowed) return null
    val previous = source.decodeToString(span.byteStart, span.byteEnd, throwOnInvalidSequence = true)
    if (value == previous) return null
    // Independently guard the local allowlist invariant: a shift is exactly one
    // primary combining acute on otherwise unchanged spelling, at fixed byte width.
    val acute = '\u0301'
    if (value.count { it == acute } != 1 || previous.count { it == acute } != 1 ||
        value.replace(acute.toString(), "") != previous.replace(acute.toString(), "")) return null
    return value.encodeToByteArray().takeIf { it.size == span.byteEnd - span.byteStart }
}

internal data class PreparedStressSlot(val segment: Int, val byteStart: Int, val byteEnd: Int)

/** Null is an explicit abstention for exactly this slot, never an omitted decision. */
internal data class PreparedStressBatchChoice(val slot: PreparedStressSlot, val replacement: String?)

internal data class PreparedStressOutputSegment(val partIndex: Int, val role: VoiceRole, val text: String)

internal sealed interface PreparedStressBatchResult {
    data object Rejected : PreparedStressBatchResult
    class Accepted(
        partRoles: List<VoiceRole>,
        segments: List<PreparedStressOutputSegment>,
        val changes: Int,
    ) : PreparedStressBatchResult {
        val partRoles: List<VoiceRole> = immutable(partRoles)
        val segments: List<PreparedStressOutputSegment> = immutable(segments)
    }
}

/** null replacement is explicit abstention for this exact eligible span. */
internal data class PreparedStressProposal(
    val digest: String,
    val segment: Int,
    val byteStart: Int,
    val byteEnd: Int,
    val replacement: String?,
)

internal sealed interface PreparedStressDecision {
    data object Rejected : PreparedStressDecision
    data object Abstained : PreparedStressDecision
    data class Applied(val segment: Int, val text: String) : PreparedStressDecision
}

private val contentToken = Regex("[^\\s\\p{Z}]+")
private fun alignPrepared(
    partIndex: Int,
    role: VoiceRole,
    stressed: String,
    trace: List<StressTraceSpan>,
    prepared: List<String>,
): List<PreparedStressSegment> {
    val source = contentToken.findAll(stressed).iterator()
    var traceIndex = 0
    val result = prepared.map { text ->
        // UTF-16 indices of token boundaries convert only after matching the exact, strict bytes.
        require(text.encodeToByteArray().decodeToString(throwOnInvalidSequence = true) == text)
        val spans = buildList {
            for (token in contentToken.findAll(text)) {
                val original = source.next()
                check(original.value == token.value) { "Prepared segmentation changed traced text" }
                val start = original.range.first
                val end = original.range.last + 1
                while (traceIndex < trace.size && trace[traceIndex].end <= start) traceIndex++
                var index = traceIndex
                while (index < trace.size && trace[index].start < end) {
                    val ref = trace[index++]
                    val left = maxOf(start, ref.start)
                    val right = minOf(end, ref.end)
                    if (left >= right) continue
                    check(ref.allowed.isEmpty() || left == ref.start && right == ref.end) { "Candidate was split" }
                    val first = token.range.first + (left - start)
                    val last = token.range.first + (right - start)
                    add(PreparedStressSpan(text.substring(0, first).encodeToByteArray().size,
                        text.substring(0, last).encodeToByteArray().size, ref.origin, ref.allowed))
                }
            }
        }
        PreparedStressSegment(partIndex, role, text, spans)
    }
    check(!source.hasNext()) { "Prepared segmentation lost traced text" }
    return result
}

private fun <T> immutable(values: List<T>): List<T> = Collections.unmodifiableList(values.toList())
