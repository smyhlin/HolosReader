package com.holos.reader.remote

import com.holos.reader.epub.EpubStreamingParser
import com.holos.reader.g2p.ContextualHomographResolver
import com.holos.reader.g2p.StressDictionaryLookup
import com.holos.reader.g2p.StressLookupResult
import com.holos.reader.g2p.StressOrigin
import com.holos.reader.g2p.StressVariant
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole
import org.junit.Assert.*
import org.junit.Test

class ReaderPreparedStressSnapshotTest {
    private val dictionary = StressDictionaryLookup {
        when (it) {
            "замок" -> ambiguous(2, 4)
            "мука" -> ambiguous(2, 4)
            "великого" -> StressLookupResult.Unambiguous(intArrayOf(4))
            else -> null
        }
    }

    private fun ambiguous(vararg positions: Int) =
        StressLookupResult.Ambiguous(positions.map { StressVariant(intArrayOf(it), intArrayOf()) })

    private fun snapshot(parts: List<PreparedStressPart>, rules: String? = null, limit: Int = 2000, block: Int = 7):
        PreparedStressSnapshot {
        var modelCalls = 0
        val result = PreparedStressSnapshot.prepare(block, parts, limit, UkrainianStressifier(
            dictionary, rules?.let { UserStressOverrides().apply { loadFromText(it) } },
            contextualResolver = ContextualHomographResolver { _, _, _, _ -> modelCalls++; null },
        ))
        assertEquals("Preparation snapshot must not call a model", 0, modelCalls)
        return result
    }

    private fun PreparedStressSegment.word(span: PreparedStressSpan) =
        utf8().decodeToString(span.byteStart, span.byteEnd, throwOnInvalidSequence = true)

    private fun PreparedStressSnapshot.proposal(segment: Int, span: PreparedStressSpan, replacement: String?) =
        PreparedStressProposal(digest, segment, span.byteStart, span.byteEnd, replacement)

    @Test fun protectedAndGeneratedSpansNeverAcceptChangesEvenIfTheyLookAmbiguous() {
        val input = listOf(PreparedStressPart(VoiceRole.NARRATOR,
            "На пагорбі замок. Біля клубу за́мок. Інший замок. Мука. Вѐликого."))
        val frozen = snapshot(input, "інший замок=білий замок\nмука=мука́")
        val segment = frozen.segments.single()
        val groups = segment.spans.groupBy { it.source }
        fun words(source: StressOrigin) = groups.getValue(source).map { segment.word(it) }
        assertTrue("за́мок" in words(StressOrigin.AUTHOR))
        assertTrue("Вѐликого" in words(StressOrigin.AUTHOR))
        assertTrue(words(StressOrigin.PHRASE_OVERRIDE).any { it.replace("́", "") == "замок" })
        assertEquals(listOf("мука́"), words(StressOrigin.EXACT_OVERRIDE))
        assertTrue(words(StressOrigin.GENERATED).isNotEmpty())
        val open = groups.getValue(StressOrigin.AMBIGUOUS_AUTOMATIC).single()
        assertEquals(setOf("за́мок", "замо́к"), open.allowed.toSet())
        for (span in segment.spans.filter { it.source != StressOrigin.AMBIGUOUS_AUTOMATIC }) {
            assertEquals(emptyList<String>(), span.allowed)
            assertSame(PreparedStressDecision.Rejected, frozen.validate(frozen.proposal(0, span, "замо́к")))
            val protectedSlot = PreparedStressSlot(0, span.byteStart, span.byteEnd)
            assertSame(PreparedStressBatchResult.Rejected,
                frozen.validateBatch(frozen.digest, listOf(PreparedStressBatchChoice(protectedSlot, null))))
        }
        val proposal = frozen.proposal(0, open, "замо́к")
        val proof = frozen.validate(proposal) as PreparedStressDecision.Applied
        val text = segment.text
        val before = text.encodeToByteArray()
        val after = proof.text.encodeToByteArray()
        assertArrayEquals(before.copyOfRange(0, open.byteStart), after.copyOfRange(0, open.byteStart))
        assertArrayEquals(before.copyOfRange(open.byteEnd, before.size), after.copyOfRange(open.byteEnd, after.size))
        assertEquals("замо́к", after.decodeToString(open.byteStart, open.byteEnd))
        val batch = frozen.validateBatch(frozen.digest,
            listOf(PreparedStressBatchChoice(PreparedStressSlot(0, open.byteStart, open.byteEnd), "замо́к")))
            as PreparedStressBatchResult.Accepted
        assertArrayEquals(after, batch.segments.single().text.encodeToByteArray())
        assertEquals(text, frozen.segments.single().text)
    }

    @Test fun exactUtf8DigestBindsRoleBoundaryAndBlockAndRejectsStaleOrMalformedSpans() {
        val parts = listOf(
            PreparedStressPart(VoiceRole.NARRATOR, "Край замок. Далі старий замок."),
            PreparedStressPart(VoiceRole.SYSTEM, "Замок."),
            PreparedStressPart(VoiceRole.DIALOGUE, "Замок."),
        )
        val frozen = snapshot(parts, limit = 16)
        assertTrue(frozen.segments.count { it.partIndex == 0 } > 1)
        assertEquals(VoiceRole.SYSTEM, frozen.segments.first { it.partIndex == 1 }.role)
        assertEquals(VoiceRole.DIALOGUE, frozen.segments.first { it.partIndex == 2 }.role)
        val s = frozen.segments.first()
        val span = s.spans.single { it.source == StressOrigin.AMBIGUOUS_AUTOMATIC }
        val proposal = frozen.proposal(0, span, "замо́к")
        assertTrue(span.byteStart > s.text.indexOf("за"))
        assertSame(PreparedStressDecision.Rejected, frozen.validate(proposal.copy(byteStart = span.byteStart + 1)))
        assertSame(PreparedStressDecision.Rejected, frozen.validate(proposal.copy(byteEnd = span.byteEnd + 1)))
        assertSame(PreparedStressDecision.Rejected, frozen.validate(proposal.copy(segment = -1)))
        assertSame(PreparedStressDecision.Rejected, frozen.validate(proposal.copy(digest = "00")))
        for (replacement in listOf("замок", "зАмо́к", "замо̀к", "за́мо́к", "замо́к!", s.word(span))) {
            assertSame(PreparedStressDecision.Rejected, frozen.validate(proposal.copy(replacement = replacement)))
        }
        assertSame(PreparedStressDecision.Abstained, frozen.validate(proposal.copy(replacement = null)))
        assertSame(PreparedStressDecision.Rejected, snapshot(parts, block = 19, limit = 16).validate(proposal))
        assertSame(PreparedStressDecision.Rejected, snapshot(parts.reversed(), limit = 16).validate(proposal))
        assertSame(PreparedStressDecision.Rejected, snapshot(parts.map { it.copy(raw = it.raw + " Так.") }, limit = 16).validate(proposal))
        assertEquals(frozen.digest, snapshot(parts, limit = 16).digest)
        s.utf8().fill(0)
        assertTrue(s.utf8().any { it != 0.toByte() })
        assertThrows(UnsupportedOperationException::class.java) { (span.allowed as MutableList<String>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (frozen.segments as MutableList<PreparedStressSegment>).clear() }
    }

    @Test fun finalSegmentsRemainByteForByteEquivalentToOrdinaryPreparation() {
        val inputs = listOf(
            PreparedStressPart(VoiceRole.NARRATOR, "Було 12 яблук.\tНа дверях висів замок."),
            PreparedStressPart(VoiceRole.SYSTEM, "───"),
            PreparedStressPart(VoiceRole.DIALOGUE, "Ми читали про за+мок і вѐликого."),
        )
        val rules = UserStressOverrides().apply { loadFromText("на дверях=біля майстерні\nбіля майстерні=поруч замок") }
        val stress = UkrainianStressifier(dictionary, rules)
        val frozen = PreparedStressSnapshot.prepare(7, inputs, 22, stress)
        for ((partId, source) in inputs.withIndex()) {
            assertEquals(readerNarrationSegments(source.raw, 22, stress::stressify),
                frozen.segments.filter { it.partIndex == partId }.map { it.text })
        }
        assertFalse(frozen.segments.any { it.text.any(Char::isDigit) })
        assertTrue(frozen.segments.flatMap { it.spans }.any { it.source == StressOrigin.PHRASE_OVERRIDE })
        assertTrue(frozen.segments.filter { it.partIndex == 2 }.flatMap { it.spans }.count { it.source == StressOrigin.AUTHOR } >= 2)
    }
}
