package com.holos.reader.remote

import com.holos.reader.util.BoundedJson
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal const val CONTEXTUAL_STRESS_FIXTURE_PROFILE = "synthetic-stress-slot-v1"
internal const val MAX_STRESS_RESPONSE_BYTES = 32 * 1024

/**
 * The only presently qualified profile is a deterministic diagnostic fixture.
 * Add a model profile only after independent quality, abstention and rights review.
 */
internal data class ReaderContextualStressProfile(val name: String, val recipe: String) {
    init {
        require(name == CONTEXTUAL_STRESS_FIXTURE_PROFILE)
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
) {
    fun body(): ByteArray = request.copyOf()

    fun accept(bytes: ByteArray): List<PreparedStressOutputSegment> {
        require(bytes.size <= MAX_STRESS_RESPONSE_BYTES)
        val response = BoundedJson(bytes.decodeToString(throwOnInvalidSequence = true)).read()
        require(response.keys == setOf("version", "profile", "textMode", "snapshotSha256", "projectionSha256",
            "requestSha256", "decisionsSha256", "decisions"))
        require(response["version"] == 1.toBigDecimal() && response["profile"] == profile &&
            response["textMode"] == READER_PREPARED_TEXT_MODE && response["snapshotSha256"] == snapshot.digest &&
            response["projectionSha256"] == projection && response["requestSha256"] == request.digest())
        val rows = response["decisions"] as? List<*> ?: throw IllegalArgumentException("Missing decisions")
        require(rows.size == snapshot.eligibleSlots.size)
        val decisions = rows.zip(snapshot.eligibleSlots).map { (raw, slot) ->
            val row = raw as? Map<*, *> ?: throw IllegalArgumentException("Invalid decision")
            require(row.keys == setOf("segmentIndex", "byteStart", "byteEnd", "replacement"))
            require(row["segmentIndex"] == slot.segment.toBigDecimal() &&
                row["byteStart"] == slot.byteStart.toBigDecimal() && row["byteEnd"] == slot.byteEnd.toBigDecimal())
            val replacement = row["replacement"]
            require(replacement == null || replacement is String)
            PreparedStressBatchChoice(slot, replacement as String?)
        }
        val decisionsSha = stressSha {
            frame("holos-reader-prepared-stress-decisions-v1")
            identity(snapshot.digest, profile)
            write(projection.digestBytes())
            write(request.digest().digestBytes())
            writeInt(decisions.size)
            for ((slot, replacement) in decisions) {
                position(slot)
                writeByte(if (replacement == null) 0 else 1)
                if (replacement != null) frame(replacement)
            }
        }
        require(response["decisionsSha256"] == decisionsSha)
        val result = snapshot.validateBatch(snapshot.digest, decisions) as? PreparedStressBatchResult.Accepted
            ?: throw IllegalArgumentException("Unauthorized stress decision")
        return result.segments
    }

    companion object {
        fun create(snapshot: PreparedStressSnapshot, profile: String): ReaderStressExchange? {
            val slots = snapshot.eligibleSlots
            if (slots.isEmpty()) return null
            val indices = slots.map { it.segment }.distinct()
            require(indices.size <= 16 && slots.size <= 32)
            val segments = indices.map { index ->
                snapshot.segments[index].text.also {
                    require(it.encodeToByteArray().size <= 4096 && it.codePointCount(0, it.length) <= 2000)
                }
            }
            val variants = slots.map { slot ->
                snapshot.segments[slot.segment].spans.single {
                    it.byteStart == slot.byteStart && it.byteEnd == slot.byteEnd
                }.allowed.also { choices ->
                    require(choices.size in 2..8 && choices.all { it.encodeToByteArray().size <= 64 })
                }
            }
            val projection = stressSha {
                frame("holos-reader-prepared-stress-projection-v1")
                identity(snapshot.digest, profile)
                writeInt(indices.size)
                for ((index, text) in indices.zip(segments)) {
                    writeInt(index)
                    frame(text)
                }
                writeInt(slots.size)
                for ((slot, allowed) in slots.zip(variants)) {
                    position(slot)
                    writeInt(allowed.size)
                    allowed.forEach { frame(it) }
                }
            }
            val segmentsJson = indices.zip(segments).joinToString(",") { (index, text) ->
                """{"segmentIndex":$index,"text":${readerJsonQuote(text)}}"""
            }
            val slotsJson = slots.zip(variants).joinToString(",") { (slot, allowed) ->
                val words = allowed.joinToString(",", transform = ::readerJsonQuote)
                """{"segmentIndex":${slot.segment},"byteStart":${slot.byteStart},"byteEnd":${slot.byteEnd},"allowed":[$words]}"""
            }
            val body = """{"version":1,"profile":${readerJsonQuote(profile)},"textMode":"$READER_PREPARED_TEXT_MODE","snapshotSha256":"${snapshot.digest}","projectionSha256":"$projection","segments":[$segmentsJson],"slots":[$slotsJson]}""".encodeToByteArray()
            require(body.size <= 64 * 1024)
            return ReaderStressExchange(snapshot, profile, projection, body)
        }
    }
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
