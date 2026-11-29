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
import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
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
        assertEquals("Research snapshot must not call a model", 0, modelCalls)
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

    @Test fun sameBytesDifferentAccentOriginNeverShareSnapshotIdentity() {
        val inferred = snapshot(listOf(PreparedStressPart(VoiceRole.NARRATOR, "замок.")))
        val explicit = snapshot(listOf(PreparedStressPart(VoiceRole.NARRATOR, "за́мок.")))
        assertEquals(inferred.segments.single().text, explicit.segments.single().text)
        val automatic = inferred.segments.single().spans.single()
        assertNotEquals(inferred.digest, explicit.digest)
        assertSame(PreparedStressDecision.Rejected, explicit.validate(inferred.proposal(0, automatic, "замо́к")))
    }

    private fun PreparedStressSnapshot.choice(slot: PreparedStressSlot, shift: Boolean): PreparedStressBatchChoice {
        val segment = segments[slot.segment]
        val span = segment.spans.single { it.byteStart == slot.byteStart && it.byteEnd == slot.byteEnd }
        return PreparedStressBatchChoice(slot, if (shift) span.allowed.first { it != segment.word(span) } else null)
    }

    @Test fun batchCommitsOnlyAuthorizedBytesAcrossRealHtmlVoiceAndTransportBoundaries() {
        val html = "<body><p id='core'>Коло <em>замок</em>. Далі замок. «Увечері мука!» — " +
            "він відповів. Бережи за&#769;мок.</p><p id='adjacent'>Замо́к.</p></body>"
        val chapter = EpubStreamingParser.parseHtmlToRichBlocksWithAnchors(html)
        val source = chapter.blocks[chapter.anchorToBlock.getValue("core")]
        val adjacent = chapter.blocks[chapter.anchorToBlock.getValue("adjacent")]
        assertTrue(source.spans.isNotEmpty())
        assertFalse(source.text.contains("<em>"))
        assertTrue(source.text.contains("за́мок"))
        fun route(raw: String) = AdaptiveVoiceRouter.segmentParagraph(raw).map { PreparedStressPart(it.role, it.text) }
        val routed = route(source.text)
        assertTrue(routed.any { it.role == VoiceRole.DIALOGUE })
        val parts = routed.take(1) + PreparedStressPart(VoiceRole.SYSTEM, "───") + routed.drop(1)
        val frozen = snapshot(parts, limit = 16, block = source.index)
        assertTrue(frozen.segments.count { it.partIndex == 0 } > 1)
        assertFalse(frozen.segments.any { it.partIndex == 1 })
        val eligible = frozen.eligibleSlots
        assertEquals(3, eligible.size)
        assertEquals(setOf(VoiceRole.NARRATOR, VoiceRole.DIALOGUE), eligible.map { frozen.segments[it.segment].role }.toSet())
        val decisions = eligible.mapIndexed { index, slot -> frozen.choice(slot, shift = index != 1) }
        val accepted = frozen.validateBatch(frozen.digest, decisions.reversed()) as PreparedStressBatchResult.Accepted
        assertEquals(2, accepted.changes)
        assertEquals(parts.map { it.role }, accepted.partRoles)
        assertEquals(frozen.segments.map { it.partIndex to it.role }, accepted.segments.map { it.partIndex to it.role })
        val repeated = frozen.validateBatch(frozen.digest, decisions) as PreparedStressBatchResult.Accepted
        assertEquals(accepted.segments, repeated.segments)
        for ((index, segment) in frozen.segments.withIndex()) {
            val before = segment.utf8()
            val expected = before.copyOf()
            val result = accepted.segments[index].text.encodeToByteArray()
            for ((slot, replacement) in decisions.filter { it.slot.segment == index }) {
                replacement?.encodeToByteArray()?.copyInto(expected, slot.byteStart)
            }
            assertArrayEquals(expected, result)
            assertEquals(before.size, result.size)
            assertArrayEquals(before, segment.utf8())
            for (span in segment.spans.filter { it.source == StressOrigin.AUTHOR }) {
                assertArrayEquals(before.copyOfRange(span.byteStart, span.byteEnd), result.copyOfRange(span.byteStart, span.byteEnd))
            }
        }
        val another = snapshot(route(adjacent.text), block = adjacent.index)
        assertSame(PreparedStressBatchResult.Rejected, another.validateBatch(frozen.digest, decisions))
        assertThrows(UnsupportedOperationException::class.java) { (accepted.segments as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (accepted.partRoles as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (eligible as MutableList<*>).clear() }
    }

    @Test fun anyInvalidDecisionPoisonsEntireBatchIncludingEarlierValidEdits() {
        val frozen = snapshot(listOf(PreparedStressPart(VoiceRole.NARRATOR, "Замок, мука. За́мок. Біля замку.")))
        val original = frozen.segments.map { it.text }
        val (first, last) = frozen.eligibleSlots
        assertEquals(0, first.segment)
        assertEquals(0, last.segment)
        val a = frozen.choice(first, shift = true)
        val b = frozen.choice(last, shift = true)
        val protected = frozen.segments.single().spans.first { it.source == StressOrigin.AUTHOR }
        val protectedSlot = PreparedStressSlot(0, protected.byteStart, protected.byteEnd)
        val badLists = listOf(
            listOf(a), listOf(a, b, b), listOf(a, a), listOf(a, a.copy(replacement = null)),
            listOf(a, b.copy(slot = last.copy(byteStart = first.byteStart + 1))), // overlap and split UTF-8
            listOf(a, b.copy(slot = last.copy(byteEnd = last.byteEnd - 1))),
            listOf(a, b.copy(slot = last.copy(segment = -1))), listOf(a, b.copy(slot = last.copy(segment = 1))),
            listOf(a, PreparedStressBatchChoice(protectedSlot, "замо́к")),
            listOf(a, PreparedStressBatchChoice(protectedSlot, null)),
        ) + listOf("мука", "мука̀", "му́ка́", "мука́!", "Му́ка", "му́ка").map { listOf(a, b.copy(replacement = it)) }
        for (choices in badLists) {
            assertSame(PreparedStressBatchResult.Rejected, frozen.validateBatch(frozen.digest, choices))
            assertEquals(original, frozen.segments.map { it.text })
        }
        assertSame(PreparedStressBatchResult.Rejected, frozen.validateBatch("0".repeat(64), listOf(a, b)))
        assertEquals(2, (frozen.validateBatch(frozen.digest, listOf(a, b)) as PreparedStressBatchResult.Accepted).changes)
    }

    @Test fun allAbstentionsOrNoEligibleSlotsReturnIdenticalPreparedBytes() {
        for (raw in listOf("Замок, мука.", "За́мок, мука́.")) {
            val frozen = snapshot(listOf(PreparedStressPart(VoiceRole.SYSTEM, "───"), PreparedStressPart(VoiceRole.DIALOGUE, raw)))
            val accepted = frozen.validateBatch(frozen.digest, frozen.eligibleSlots.map { frozen.choice(it, shift = false) })
                as PreparedStressBatchResult.Accepted
            assertEquals(0, accepted.changes)
            assertEquals(frozen.partRoles, accepted.partRoles)
            assertEquals(frozen.segments.map { it.text }, accepted.segments.map { it.text })
            if (frozen.eligibleSlots.isNotEmpty()) {
                assertSame(PreparedStressBatchResult.Rejected, frozen.validateBatch(frozen.digest, emptyList()))
            }
        }
    }

    @Test fun crossLanguageSyntheticGoldenBindsTheExactLocalSnapshot() {
        val frozen = snapshot(listOf(
            PreparedStressPart(VoiceRole.NARRATOR, "За́мок. Замок. Мука."),
            PreparedStressPart(VoiceRole.SYSTEM, "───"),
            PreparedStressPart(VoiceRole.DIALOGUE, "Замок."),
        ), limit = 9, block = 79)
        assertEquals(listOf("За́мок.", "За́мок.", "Му́ка.", "За́мок."), frozen.segments.map { it.text })
        assertEquals(listOf(0, 0, 0, 2), frozen.segments.map { it.partIndex })
        assertEquals("6d300ffe5ec73644aaed76bd69805174fc84154cf897746aec1009973c36b33c", frozen.digest)
        val decisions = listOf(
            PreparedStressBatchChoice(PreparedStressSlot(1, 0, 12), "Замо́к"),
            PreparedStressBatchChoice(PreparedStressSlot(2, 0, 10), null),
            PreparedStressBatchChoice(PreparedStressSlot(3, 0, 12), "Замо́к"),
        )
        val result = frozen.validateBatch(frozen.digest, decisions) as PreparedStressBatchResult.Accepted
        assertEquals(listOf("За́мок.", "Замо́к.", "Му́ка.", "Замо́к."), result.segments.map { it.text })
        assertEquals(2, result.changes)
        assertEquals(StressOrigin.AUTHOR, frozen.segments.first().spans.single().source)

        val body = fixture("request.json")
        val native = fixture("native-response.json")
        assertEquals("7b3406287501f23e9e75d2ee815d35bfbd10f3e945ef473237c9e876f496c422", body.labSha())
        assertEquals("812fcf57193f2b6e116c1f11272e592ba7a4d4bdda8e2f769e005cd35e44f4ec", native.labSha())
        val independentlyReplayed = verifyNativeFixture(frozen, body, native)
        val wire = checkNotNull(ReaderStressExchange.create(frozen, CONTEXTUAL_STRESS_FIXTURE_PROFILE))
        assertArrayEquals(body, wire.body())
        assertEquals(result.segments, wire.accept(native))
        assertThrows(IllegalArgumentException::class.java) {
            wire.accept(native.decodeToString().replaceFirst("Замо́к", "мука́").encodeToByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            wire.accept(native.decodeToString().replaceFirst(frozen.digest, "1".repeat(64)).encodeToByteArray())
        }
        assertEquals(result.segments, independentlyReplayed.segments)
        assertEquals(result.partRoles, independentlyReplayed.partRoles)
        assertThrows(IllegalArgumentException::class.java) { verifyNativeFixture(frozen, body + 10.toByte(), native) }
        val substituted = native.decodeToString().replaceFirst("Замо́к", "мука́").encodeToByteArray()
        assertThrows(IllegalArgumentException::class.java) { verifyNativeFixture(frozen, body, substituted) }
    }

    @Test fun unqualifiedContextLeavesAllTheAmbiguousWordsAtTheirPreparedStress() {
        val frozen = snapshot(listOf(
            PreparedStressPart(VoiceRole.NARRATOR, "На пагорбі стояв старий замок. Замок на дверях заїло. Мука."),
            PreparedStressPart(VoiceRole.DIALOGUE, "За́мок був порожній. Назавжди."),
        ), rules = "назавжди → назавжди́")
        val before = frozen.segments.map { it.text }
        assertTrue(frozen.eligibleSlots.size >= 3)
        assertTrue(frozen.eligibleSlots.all { it.segment == 0 })
        val choices = frozen.eligibleSlots.map { PreparedStressBatchChoice(it, null) }
        val accepted = frozen.validateBatch(frozen.digest, choices) as PreparedStressBatchResult.Accepted
        assertEquals(before, accepted.segments.map { it.text })
        assertEquals(0, accepted.changes)
        assertNull(ReaderStressExchange.create(snapshot(listOf(PreparedStressPart(VoiceRole.NARRATOR,
            "У за́мку залишився замо́к."))), CONTEXTUAL_STRESS_FIXTURE_PROFILE))
    }

    @Test fun stressCacheIdentityChangesWithFixtureAndOverrideRevision() {
        val profile = ReaderContextualStressProfile(CONTEXTUAL_STRESS_FIXTURE_PROFILE, "a".repeat(64))
        assertEquals("1".repeat(64), contextualPronunciationRevision("1".repeat(64), null))
        val enabled = contextualPronunciationRevision("1".repeat(64), profile)
        assertNotEquals("1".repeat(64), enabled)
        assertNotEquals(enabled, contextualPronunciationRevision("2".repeat(64), profile))
        assertNotEquals(enabled, contextualPronunciationRevision("1".repeat(64), profile.copy(recipe = "b".repeat(64))))
        assertNull(ReaderContextualStressProfile.decode("unknown:" + "a".repeat(64)))
        assertEquals(profile, ReaderContextualStressProfile.decode(profile.encode()))
    }

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/stress-atomic-golden/$name")).use { it.readBytes() }

    // JVM fixture verifier only. The normal app neither serializes this projection nor consumes responses.
    private fun verifyNativeFixture(frozen: PreparedStressSnapshot, body: ByteArray, native: ByteArray):
        PreparedStressBatchResult.Accepted {
        val request = BoundedJson(body.decodeToString(throwOnInvalidSequence = true)).read()
        val response = BoundedJson(native.decodeToString(throwOnInvalidSequence = true)).read()
        val version = 1
        val profile = "synthetic-stress-slot-v1"
        val mode = "reader-prepared-v1"
        val transcriptIdentity = mapOf("version" to version.toBigDecimal(), "profile" to profile,
            "textMode" to mode, "snapshotSha256" to frozen.digest)
        require(request.keys == transcriptIdentity.keys + setOf("projectionSha256", "segments", "slots"))
        require(response.keys == transcriptIdentity.keys + setOf("projectionSha256", "requestSha256", "decisionsSha256", "decisions"))
        require(transcriptIdentity.all { (k, v) -> request[k] == v && response[k] == v })
        val slots = frozen.eligibleSlots
        val indices = slots.map { it.segment }.distinct()
        val words = slots.map { slot ->
            frozen.segments[slot.segment].spans.single { it.byteStart == slot.byteStart && it.byteEnd == slot.byteEnd }.allowed
        }
        fun exactSlot(slot: PreparedStressSlot) = mapOf("segmentIndex" to slot.segment.toBigDecimal(),
            "byteStart" to slot.byteStart.toBigDecimal(), "byteEnd" to slot.byteEnd.toBigDecimal())
        require(request["segments"] == indices.map { mapOf("segmentIndex" to it.toBigDecimal(), "text" to frozen.segments[it].text) })
        require(request["slots"] == slots.zip(words).map { (slot, allowed) -> exactSlot(slot) + ("allowed" to allowed) })
        fun DataOutputStream.common() {
            writeInt(version); frame(profile); frame(mode); write(frozen.digest.labDigestBytes())
        }
        fun DataOutputStream.slot(value: PreparedStressSlot) {
            writeInt(value.segment); writeInt(value.byteStart); writeInt(value.byteEnd)
        }
        val projection = labSha {
            frame("holos-reader-prepared-stress-projection-v1"); common()
            writeInt(indices.size)
            for (i in indices) { writeInt(i); frame(frozen.segments[i].text) }
            writeInt(slots.size)
            for ((key, allowed) in slots.zip(words)) {
                slot(key); writeInt(allowed.size); allowed.forEach { frame(it) }
            }
        }
        require(request["projectionSha256"] == projection && response["projectionSha256"] == projection)
        val requestSha = body.labSha()
        require(response["requestSha256"] == requestSha)
        val rows = response["decisions"] as? List<*> ?: error("Missing fixture decisions")
        require(rows.size == slots.size)
        val decisions = rows.zip(slots).map { (raw, key) ->
            val row = raw as? Map<*, *> ?: error("Bad fixture decision")
            val expected = exactSlot(key)
            require(row.keys == expected.keys + "replacement")
            require(expected.all { (k, value) -> row[k] == value })
            val replacement = row["replacement"]
            require(replacement == null || replacement is String)
            PreparedStressBatchChoice(key, replacement as String?)
        }
        val decisionsSha = labSha {
            frame("holos-reader-prepared-stress-decisions-v1"); common()
            write(projection.labDigestBytes()); write(requestSha.labDigestBytes())
            writeInt(decisions.size)
            for ((key, value) in decisions) {
                slot(key)
                if (value == null) writeByte(0) else { writeByte(1); frame(value) }
            }
        }
        require(response["decisionsSha256"] == decisionsSha)
        return requireNotNull(frozen.validateBatch(frozen.digest, decisions) as? PreparedStressBatchResult.Accepted)
    }

    private fun DataOutputStream.frame(text: String) {
        val bytes = text.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }
    private fun labSha(write: DataOutputStream.() -> Unit): String =
        ByteArrayOutputStream().also { DataOutputStream(it).use(write) }.toByteArray().labSha()
    private fun ByteArray.labSha(): String = MessageDigest.getInstance("SHA-256").digest(this).readerHex()
    private fun String.labDigestBytes(): ByteArray {
        require(length == 64 && all { it in '0'..'9' || it in 'a'..'f' })
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
