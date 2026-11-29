package com.holos.reader.remote

import com.holos.reader.g2p.StressOrigin
import com.holos.reader.g2p.StressTraceSpan
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.VoiceRole
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections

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
    val segments: List<PreparedStressSegment> = immutable(segments)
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
        val segment = segments.getOrNull(proposal.segment) ?: return PreparedStressDecision.Rejected
        val span = segment.spans.singleOrNull { it.byteStart == proposal.byteStart && it.byteEnd == proposal.byteEnd }
            ?.takeIf { it.source == StressOrigin.AMBIGUOUS_AUTOMATIC } ?: return PreparedStressDecision.Rejected
        val replacement = proposal.replacement ?: return PreparedStressDecision.Abstained
        if (replacement !in span.allowed) return PreparedStressDecision.Rejected
        val bytes = segment.utf8()
        val before = bytes.decodeToString(span.byteStart, span.byteEnd, throwOnInvalidSequence = true)
        if (before == replacement) return PreparedStressDecision.Rejected
        // The allowlist is derived by placing one and only one primary acute on unchanged
        // base spelling. Equal byte width guarantees no other source/boundary can shift.
        val replacementBytes = replacement.encodeToByteArray()
        if (replacementBytes.size != span.byteEnd - span.byteStart) return PreparedStressDecision.Rejected
        replacementBytes.copyInto(bytes, span.byteStart)
        return PreparedStressDecision.Applied(proposal.segment, bytes.decodeToString(throwOnInvalidSequence = true))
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
                val text = readerNarrationSegments(part.raw, maxPoints) { normalized ->
                    preparation.stressifyWithProvenance(normalized).also { trace = it }.first
                }
                alignPrepared(index, part.role, trace.first, trace.second, text)
            }
            return PreparedStressSnapshot(blockId, source, final)
        }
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
