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
        val batches: List<ReaderStressExchange>
        try {
            snapshot = PreparedStressSnapshot.prepare(block, parts, maxPoints, stressifier())
            batches = ReaderStressExchange.createBatches(snapshot, profile.name)
        } catch (_: Exception) {
            cancel.check()
            throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED)
        }
        // Protected-only blocks do not need an analysis request.
        if (batches.isEmpty()) return snapshot.segments.map { PreparedStressOutputSegment(it.partIndex, it.role, it.text) }
        if (batches.size == 1) {
            return api.resolveStress(batches.single(), profile, cancel, maySendText)
        }
        val allDecisions = ArrayList<PreparedStressBatchChoice>(snapshot.eligibleSlots.size)
        for (batch in batches) {
            cancel.check()
            allDecisions.addAll(api.resolveStressDecisions(batch, profile, cancel, maySendText))
        }
        val result = snapshot.validateBatch(snapshot.digest, allDecisions) as? PreparedStressBatchResult.Accepted
            ?: throw ReaderApiException(ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED)
        return result.segments
    }
}
