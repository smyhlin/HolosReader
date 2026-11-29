package com.holos.reader.remote

import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole

internal class ReaderContextualStressSession(
    private val api: ReaderApiV1,
    private val profile: ReaderContextualStressProfile,
    private val stressifier: () -> UkrainianStressifier,
) {
    fun verify(capabilities: ReaderCapabilities) = profile.verify(capabilities)

    fun resolve(
        block: Int,
        raw: String,
        maxPoints: Int,
        plan: ReaderAdaptivePlan?,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
    ): List<PreparedStressOutputSegment> {
        val roles = if (plan == null || plan.isSingle) listOf(PreparedStressPart(VoiceRole.NARRATOR, raw))
            else AdaptiveVoiceRouter.segmentParagraph(raw).map { PreparedStressPart(it.role, it.text) }
        return resolveParts(block, roles, maxPoints, cancel, maySendText)
    }

    fun resolveParts(
        block: Int,
        parts: List<PreparedStressPart>,
        maxPoints: Int,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
    ): List<PreparedStressOutputSegment> {
        cancel.check()
        val snapshot: PreparedStressSnapshot
        val exchange: ReaderStressExchange?
        try {
            snapshot = PreparedStressSnapshot.prepare(block, parts, maxPoints, stressifier())
            exchange = ReaderStressExchange.create(snapshot, profile.name)
        } catch (_: Exception) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED)
        }
        // Protected-only blocks do not need an analysis request.
        if (exchange == null) return snapshot.segments.map { PreparedStressOutputSegment(it.partIndex, it.role, it.text) }
        return api.resolveStress(exchange, profile, cancel, maySendText)
    }
}
