package com.holos.reader.remote

import com.holos.reader.g2p.UkrainianStressifier
import com.holos.reader.g2p.SentenceSplitter
import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.Collections

internal const val EMOTION_READER_PREPARATION_REVISION = "uk-reader-emotion-block-v1"
internal const val EMOTION_LAB_RATE = 24000
internal const val EMOTION_LAB_BLOCK_PAUSE_FRAMES = 6240
internal const val EMOTION_LAB_RECIPE = "emotion-block-f16-v1-5e61fbb86f73b11f2093cbcbe915df886906a541908fd1c6f644b1abc305d733"
internal const val EMOTION_LAB_RECIPE_V2 = "emotion-block-f16-v2-84bf54200827f15a28019072ede629b35b8eaf32415ed409bdbcfd6c14a447d7"
internal const val EMOTION_VOICE_TRANSITION_PAUSE_MS = 135

internal val READER_PACING_PAUSES_MS = setOf(120, 130, 140, 160, 180, 200, 250)
internal const val READER_PARAGRAPH_PACING_RECIPE = "ukr-emotions-int8-paragraph-d20b9fa7-v1"

internal class ReaderEmotionProfile(
    val recipe: String,
    voices: Map<String, String>,
    val version: Int = 1,
    offlineVoices: Map<String, String> = voices,
    adaptiveOfflineVoices: Map<String, String> = offlineVoices,
) {
    val voices: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(voices))
    val offlineVoices: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(offlineVoices))
    val adaptiveOfflineVoices: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(adaptiveOfflineVoices))

    val paragraphPacing: Boolean get() = recipe == READER_PARAGRAPH_PACING_RECIPE

    init {
        require(version in 1..2 && idValue(recipe) &&
            (if (paragraphPacing) this.voices.isEmpty() else this.voices.size in 1..8) &&
            this.voices.all { idValue(it.key) && idValue(it.value) } &&
            this.offlineVoices.keys == this.voices.keys &&
            this.adaptiveOfflineVoices.keys == this.voices.keys &&
            this.offlineVoices.values.all(::idValue) &&
            this.adaptiveOfflineVoices.values.all(::idValue))
    }

    fun allowedRecipes(voice: String): Set<String> =
        listOfNotNull(voices[voice], offlineVoices[voice], adaptiveOfflineVoices[voice]).toSet()

    fun confirm(data: Map<*, *>, ordinary: Boolean = false) {
        val expectedProfile = if (version == 2) "operator-local-f16-v2" else "operator-local-f16-v1"
        val expectedOption = if (version == 2) "emotion-pacing-f16-block-v2" else "emotion-pacing-f16-block-v1"
        if (ordinary) emotionRequire(!data.containsKey("experimental") &&
            data["profile"] == expectedProfile && data["scope"] == "reader-prepared-block" &&
            data["modelPrecision"] == "float16" && data["qualityLimitations"] == listOf("anger", "disgust", "surprise"))
        else emotionRequire(data["experimental"] == true)
        emotionRequire(data["option"] == expectedOption &&
            data["emotionRecipe"] == recipe && data["textMode"] == READER_PREPARED_TEXT_MODE && data["format"] == "pcm_s16le")
        val expected = buildMap {
            put("emotionPreparedBlockVersion", version)
            put("sampleRate", EMOTION_LAB_RATE)
            put("channels", 1)
            if (version == 2) put("voiceTransitionPauseMs", EMOTION_VOICE_TRANSITION_PAUSE_MS)
            put("maxTokensIncludingSpecials", 128)
            put("maxSegmentsPerBlock", 8)
            put("maxLiveRequestBytes", 16384)
            put("maxJobBlocks", 64)
            put("maxJobChapters", 16)
            put("maxJobRequestBytes", 2097152)
            put("maxReadyReceiptBytes", 65536)
        }
        for ((key, value) in expected) emotionRequire(data.intField(key) == value)
        val observed = data.records("voices")
        emotionRequire(observed.size == voices.size && observed.all {
            it["backend"] == "ort-cpu" && it["voice"] is String && it["recipe"] is String
        })
        emotionRequire(observed.associate { it["voice"] as String to it["recipe"] as String } == voices)
        if (version == 2) {
            emotionRequire(observed.all { it["offlineRecipe"] is String && it["adaptiveOfflineRecipe"] is String })
            emotionRequire(observed.associate { it["voice"] as String to it["offlineRecipe"] as String } == offlineVoices)
            emotionRequire(observed.associate { it["voice"] as String to it["adaptiveOfflineRecipe"] as String } == adaptiveOfflineVoices)
        }
    }

    fun acceptsSelection(selected: ReaderAdaptivePlan?, primary: String): Boolean =
        paragraphPacing || if (selected == null) primary in voices && primary in offlineVoices else selected.liveRate == EMOTION_LAB_RATE &&
            selected.offlineRate == EMOTION_LAB_RATE &&
            selected.voiceIds.indices.all { slot ->
                val voiceId = selected.voiceIds[slot]
                val liveRecipe = voices[voiceId]
                val offlineRecipe = offlineVoices[voiceId]
                val adaptiveOfflineRecipe = adaptiveOfflineVoices[voiceId]
                liveRecipe != null && liveRecipe == selected.liveRecipes[slot] &&
                    (selected.offlineRecipes[slot] == adaptiveOfflineRecipe ||
                        (selected.isSingle && selected.offlineRecipes[slot] == offlineRecipe))
            }

    fun matches(other: ReaderEmotionProfile?): Boolean = other != null && version == other.version &&
        recipe == other.recipe && voices == other.voices &&
        offlineVoices == other.offlineVoices && adaptiveOfflineVoices == other.adaptiveOfflineVoices
    override fun equals(other: Any?): Boolean = other is ReaderEmotionProfile && matches(other)
    override fun hashCode(): Int {
        var result = recipe.hashCode()
        result = 31 * result + voices.hashCode()
        result = 31 * result + version
        result = 31 * result + offlineVoices.hashCode()
        result = 31 * result + adaptiveOfflineVoices.hashCode()
        return result
    }

    companion object {
        /** Exact legacy v1 paired profile (kept for v1 servers and vector compatibility). */
        val research = ReaderEmotionProfile(EMOTION_LAB_RECIPE,
            linkedMapOf("holos-uk" to "holos-fp32-speaker84-r2", "holos-uk-speaker43" to "holos-fp32-speaker43-r2"))

        /** Exact current v2 operator-local F16 profile (HolosReaderServer#166: r4 + -vt135). */
        val operatorLocalV2 = ReaderEmotionProfile(
            recipe = EMOTION_LAB_RECIPE_V2,
            voices = linkedMapOf(
                "holos-uk" to "holos-fp32-speaker84-r4",
                "holos-uk-speaker43" to "holos-fp32-speaker43-r4",
            ),
            version = 2,
            offlineVoices = linkedMapOf(
                "holos-uk" to "holos-fp32-speaker84-r4",
                "holos-uk-speaker43" to "holos-fp32-speaker43-r4",
            ),
            adaptiveOfflineVoices = linkedMapOf(
                "holos-uk" to "holos-fp32-speaker84-r4-vt135",
                "holos-uk-speaker43" to "holos-fp32-speaker43-r4-vt135",
            ),
        )
    }
}

internal data class ReaderEmotionRawPart(val text: String, val voice: String, val semanticSentenceEnd: Boolean)
internal data class ReaderEmotionSegment(val text: String, val voice: String, val recipe: String, val sentenceEnd: Boolean) {
    init {
        require(idValue(voice) && idValue(recipe) && text.isNotBlank() && text == text.trim() &&
            text.codePointCount(0, text.length) <= 2000 && !text.codePoints().anyMatch(Character::isDigit) &&
            text.encodeToByteArray().decodeToString(throwOnInvalidSequence = true) == text &&
            text.none { Character.isISOControl(it) })
    }

    fun toJson() = """{"text":${readerJsonQuote(text)},"voice":${readerJsonQuote(voice)},"recipe":${readerJsonQuote(recipe)},"sentenceEnd":$sentenceEnd}"""
}

internal class ReaderEmotionBlock(
    val chapter: Int, val block: Int, val baseSpeed: Int, val preparation: String,
    val profile: ReaderEmotionProfile, segments: List<ReaderEmotionSegment>,
) {
    val segments: List<ReaderEmotionSegment> = stable(segments)
    init {
        require(chapter >= 0 && block >= 0 && baseSpeed in 500..2500 && idValue(preparation))
        require(this.segments.size in 1..8 && !this.segments.last().sentenceEnd &&
            this.segments.all { it.recipe in profile.allowedRecipes(it.voice) })
    }

    val joinedHash = hashEmotion(this.segments.joinToString(" ") { it.text }.encodeToByteArray())
    val inputHash = transmitDigest("holos-emotion-block-input-v1") {
        word(chapter); word(block); word(baseSpeed)
        text(READER_PREPARED_TEXT_MODE); text(preparation); text(profile.recipe); word(this@ReaderEmotionBlock.segments.size)
        for (part in this@ReaderEmotionBlock.segments) {
            text(part.text); text(part.voice); text(part.recipe); flag(part.sentenceEnd)
        }
    }
    fun config() = """"emotionPreparedBlockVersion":${profile.version},"textMode":"$READER_PREPARED_TEXT_MODE","preparationRevision":${readerJsonQuote(preparation)},"emotionRecipe":${readerJsonQuote(profile.recipe)},"baseSpeedMilli":$baseSpeed"""
    fun pieces() = segments.joinToString(",", "[", "]") { it.toJson() }
    fun liveBody() = """{${config()},"chapter":$chapter,"block":$block,"segments":${pieces()}}""".encodeToByteArray().also { require(it.size <= 16384) }

    fun verifyDecision(input: String?, joined: String?, speed: Int, pause: Int, decision: String?): ReaderEmotionDecision {
        val multiplier = paceMultipliers[pause]
        emotionRequire(input == inputHash && joined == joinedHash && multiplier != null &&
            speed == ((baseSpeed * checkNotNull(multiplier) + 500) / 1000).coerceIn(500, 2500))
        val expected = transmitDigest("holos-emotion-block-decision-v1") {
            sha(inputHash); sha(joinedHash); word(speed); word(pause); word(EMOTION_LAB_RATE)
        }
        emotionRequire(decision == expected)
        return ReaderEmotionDecision(chapter, block, inputHash, joinedHash, speed, pause, expected)
    }

    companion object {
        /** Whole logical chapter block. Route original text before normalization so adaptive presets retain their roles. */
        fun prepareReaderBlock(
            chapter: Int, blockId: Int, baseSpeed: Int, profile: ReaderEmotionProfile,
            raw: String, selected: ReaderAdaptivePlan?, primary: String, stressifier: UkrainianStressifier,
            capPoints: Int = 2000,
            forOffline: Boolean = false,
            resolveStress: ((List<PreparedStressPart>) -> List<PreparedStressOutputSegment>)? = null,
        ): ReaderEmotionBlock {
            try {
                require(profile.acceptsSelection(selected, primary))
                val routed = if (selected == null || selected.isSingle) {
                    listOf(com.holos.reader.tts.VoiceSegment(VoiceRole.NARRATOR, raw))
                } else AdaptiveVoiceRouter.segmentParagraph(raw)
                val pieces = routed.flatMap { role ->
                    val sentences = mutableListOf<String>()
                    for (candidate in SentenceSplitter.splitSemanticSentences(role.text)) {
                        val previous = sentences.lastOrNull()
                        // Keep uncertain text (number/date fragments, lowercase attribution)
                        // together for normalization; never promote punctuation we add later.
                        if (previous != null && !isEmotionSentenceBoundary(previous, candidate)) {
                            sentences[sentences.lastIndex] = "$previous $candidate"
                        } else sentences += candidate
                    }
                    sentences.map { sentence -> PreparedStressPart(role.role, sentence) }
                }
                require(pieces.size in 1..8)
                fun recipeFor(role: VoiceRole, voice: String): String = when {
                    !forOffline -> requireNotNull(profile.voices[voice])
                    selected != null -> selected.offlineRecipes[role.ordinal]
                    else -> requireNotNull(profile.offlineVoices[voice])
                }
                val parts = pieces.mapIndexed { i, part ->
                    val voice = selected?.voiceIds?.get(part.role.ordinal) ?: primary
                    val next = pieces.getOrNull(i + 1)?.raw
                    ReaderEmotionRawPart(part.raw, voice, next != null && isEmotionSentenceBoundary(part.raw, next))
                }
                val result = if (resolveStress == null) {
                    val accents = stressifier.withoutContextualResolver()
                    val segments = pieces.indices.flatMap { i ->
                        val part = parts[i]
                        val recipe = recipeFor(pieces[i].role, part.voice)
                        val prepared = readerNarrationSegments(part.text, capPoints, accents::stressify)
                        require(prepared.isNotEmpty())
                        prepared.mapIndexed { segIdx, text ->
                            ReaderEmotionSegment(text, part.voice, recipe, part.semanticSentenceEnd && segIdx == prepared.lastIndex)
                        }
                    }
                    ReaderEmotionBlock(chapter, blockId, baseSpeed, EMOTION_READER_PREPARATION_REVISION, profile, segments)
                } else {
                    val resolved = resolveStress(pieces)
                    require(resolved.map { it.partIndex }.distinct() == pieces.indices.toList())
                    require(resolved.zipWithNext().all { (left, right) -> left.partIndex <= right.partIndex })
                    val segments = resolved.mapIndexed { index, segment ->
                        require(segment.role == pieces[segment.partIndex].role)
                        val part = parts[segment.partIndex]
                        val endOfPart = resolved.getOrNull(index + 1)?.partIndex != segment.partIndex
                        ReaderEmotionSegment(segment.text, part.voice, recipeFor(segment.role, part.voice),
                            part.semanticSentenceEnd && endOfPart)
                    }
                    ReaderEmotionBlock(chapter, blockId, baseSpeed, EMOTION_READER_PREPARATION_REVISION, profile, segments)
                }
                return result.also { it.liveBody() }
            } catch (_: IllegalArgumentException) {
                throw ReaderApiException(ReaderApiProblem.PREPARATION_FAILED)
            }
        }

        /** The caller supplies actual semantic cuts, not punctuation added during preparation. */
        fun prepare(
            chapter: Int, block: Int, baseSpeed: Int, profile: ReaderEmotionProfile,
            parts: List<ReaderEmotionRawPart>, stressifier: UkrainianStressifier, maxSegmentPoints: Int = 2000,
        ): ReaderEmotionBlock {
            require(parts.size in 1..8 && maxSegmentPoints in 1..2000 && !parts.last().semanticSentenceEnd)
            val accents = stressifier.withoutContextualResolver()
            val segments = parts.flatMap { part ->
                val recipe = requireNotNull(profile.voices[part.voice])
                val prepared = readerNarrationSegments(part.text, maxSegmentPoints, accents::stressify)
                require(prepared.isNotEmpty())
                prepared.mapIndexed { i, text ->
                    ReaderEmotionSegment(text, part.voice, recipe, part.semanticSentenceEnd && i == prepared.lastIndex)
                }
            }
            return ReaderEmotionBlock(chapter, block, baseSpeed, EMOTION_READER_PREPARATION_REVISION, profile, segments)
        }
    }
}

internal data class ReaderEmotionDecision(
    val chapter: Int, val block: Int, val inputHash: String, val joinedHash: String, val speed: Int, val pause: Int, val sha256: String,
)

internal class ReaderEmotionJob(val id: String, blocks: List<ReaderEmotionBlock>) {
    val blocks: List<ReaderEmotionBlock> = stable(blocks)
    val path get() = "/v1/jobs/$id"
    val first: ReaderEmotionBlock
    val chapters: List<Int>
    init {
        require(id.matches(Regex("[0-9a-f]{32}")) && this.blocks.size in 1..64)
        first = this.blocks.first()
        require(this.blocks.all { it.baseSpeed == first.baseSpeed && it.preparation == first.preparation &&
            it.profile.matches(first.profile) && it.liveBody().size <= 16384 })
        require(this.blocks.zipWithNext().all { (a, b) -> a.chapter < b.chapter || a.chapter == b.chapter && a.block < b.block })
        chapters = stable(this.blocks.map { it.chapter }.distinct())
        require(chapters.size <= 16)
    }

    val inputPlan = orderedEmotionPlan("holos-emotion-plan-input-v1", this.blocks, this.blocks.map { it.inputHash })
    private val json = """{"config":{${first.config()},"pacingInputPlanSha256":"$inputPlan"},"chapters":[""" +
        chapters.joinToString(",") { id ->
            """{"id":$id,"blocks":[""" + this.blocks.filter { it.chapter == id }.joinToString(",") {
                """{"id":${it.block},"segments":${it.pieces()}}"""
            } + "]}"
        } + "]}"
    init { require(json.encodeToByteArray().size <= 2 * 1024 * 1024) }
    fun body(): ByteArray = json.encodeToByteArray()
    val requestHash = hashEmotion(body())

    fun verifyIdentity(data: Map<*, *>) {
        emotionRequire(data["requestSha256"] == requestHash && data["pacingInputPlanSha256"] == inputPlan &&
            data["recipe"] == first.profile.recipe && data["emotionRecipe"] == first.profile.recipe &&
            data["textMode"] == READER_PREPARED_TEXT_MODE && data.intField("sampleRate") == EMOTION_LAB_RATE &&
            data.intField("emotionPreparedBlockVersion") == first.profile.version && data.intField("baseSpeedMilli") == first.baseSpeed)
    }

    fun verifyReady(data: Map<*, *>): ReaderEmotionReady {
        verifyIdentity(data)
        emotionRequire(data["state"] == "ready")
        val records = data.records("emotionBlockDecisions")
        emotionRequire(records.size == blocks.size)
        val decisions = records.zip(blocks).map { (value, source) ->
            emotionRequire(value.intField("chapter") == source.chapter && value.intField("block") == source.block)
            source.verifyDecision(value["blockInputSha256"] as? String, value["joinedTextSha256"] as? String,
                value.intField("effectiveSpeedMilli"), value.intField("sentencePauseMs"), value["blockDecisionSha256"] as? String)
        }
        val plan = orderedEmotionPlan("holos-emotion-plan-decisions-v1", blocks, decisions.map { it.sha256 })
        emotionRequire(plan == data["pacingPlanSha256"])
        val chapterRecords = data.records("emotionChapterReceipts")
        emotionRequire(chapterRecords.size == chapters.size)
        val chapterReceipts = chapterRecords.zip(chapters).map { (value, chapter) ->
            emotionRequire(value.intField("chapter") == chapter && value.intField("sampleRate") == EMOTION_LAB_RATE)
            val entries = value.records("artifacts")
            emotionRequire(entries.size == ReaderChapterArtifact.entries.size)
            val artifacts = entries.zip(ReaderChapterArtifact.entries).map { (entry, type) ->
                val length = entry.intField("bytes")
                val sha = entry["sha256"] as? String
                emotionRequire(entry["name"] == type.nameOnServer && length.toLong() in 1..type.maxBytes && digestValue(sha))
                ReaderEmotionArtifact(type, length, checkNotNull(sha))
            }
            val expected = transmitDigest("holos-emotion-chapter-artifact-v1") {
                word(chapter); word(EMOTION_LAB_RATE); word(artifacts.size)
                for (artifact in artifacts) { text(artifact.type.nameOnServer); word(artifact.bytes); sha(artifact.sha256) }
            }
            emotionRequire(value["receiptSha256"] == expected)
            ReaderEmotionChapter(chapter, stable(artifacts), expected)
        }
        val final = transmitDigest("holos-emotion-final-receipt-v1") {
            sha(requestHash); sha(inputPlan); sha(plan); word(chapterReceipts.size)
            for (chapter in chapterReceipts) sha(chapter.sha256)
        }
        emotionRequire(data["finalReceiptSha256"] == final)
        return ReaderEmotionReady(requestHash, plan, final, stable(decisions), stable(chapterReceipts))
    }
}

internal data class ReaderEmotionArtifact(val type: ReaderChapterArtifact, val bytes: Int, val sha256: String)
internal data class ReaderEmotionChapter(val chapter: Int, val artifacts: List<ReaderEmotionArtifact>, val sha256: String)
internal class ReaderEmotionReady(
    val request: String, val plan: String, val sha256: String, val decisions: List<ReaderEmotionDecision>, val chapters: List<ReaderEmotionChapter>,
)
private fun isEmotionSentenceBoundary(before: String, after: String): Boolean {
    val last = before.trimEnd().trimEnd('»', '”', '"', '\'', '’', ')', ']', '}')
    val mark = last.lastOrNull()
    val next = after.firstOrNull { it.isLetterOrDigit() }
    return next?.isUpperCase() == true && mark in listOf('.', '?', '!', '…') &&
        last.any { it.isLetter() } && (mark != '.' || last.dropLast(1).lastOrNull()?.isDigit() != true)
}

private val paceMultipliers = mapOf(160 to 1040, 130 to 1060, 120 to 1080, 250 to 930, 200 to 960, 140 to 1050, 180 to 1000)

internal fun emotionRequire(valid: Boolean) {
    if (!valid) throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
}
internal fun Map<*, *>.intField(key: String): Int =
    runCatching { (this[key] as BigDecimal).intValueExact() }.getOrElse { throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE) }

internal fun Map<*, *>.records(key: String): List<Map<*, *>> = (this[key] as? List<*>)?.map {
    it as? Map<*, *> ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)
} ?: throw ReaderApiException(ReaderApiProblem.INCOMPATIBLE)

internal fun hashEmotion(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()
private fun idValue(s: String) = s.length in 1..128 && s.all { it in '!'..'~' }
private fun digestValue(s: String?) = s?.matches(Regex("[0-9a-f]{64}")) == true
private fun <T> stable(items: List<T>): List<T> = Collections.unmodifiableList(items.toList())

private class EmotionTranscript {
    private val buffer = ByteArrayOutputStream()
    private val out = DataOutputStream(buffer)
    fun word(v: Int) { require(v >= 0); out.writeInt(v) }
    fun text(v: String) { val bytes = v.encodeToByteArray(); word(bytes.size); out.write(bytes) }
    fun sha(v: String) { require(digestValue(v)); v.chunked(2).forEach { out.writeByte(it.toInt(16)) } }
    fun flag(v: Boolean) = out.writeByte(if (v) 1 else 0)
    fun domain(v: String) { out.write((v + "\n").encodeToByteArray()) }
    fun result() = hashEmotion(buffer.toByteArray())
}
private fun transmitDigest(domain: String, write: EmotionTranscript.() -> Unit) =
    EmotionTranscript().apply { domain(domain); write() }.result()
private fun orderedEmotionPlan(domain: String, blocks: List<ReaderEmotionBlock>, digests: List<String>) =
    transmitDigest(domain) {
        word(blocks.size)
        for ((block, sha) in blocks.zip(digests)) { word(block.chapter); word(block.block); sha(sha) }
    }
