package com.holos.reader.remote

import com.holos.reader.tts.AdaptiveVoiceRouter
import com.holos.reader.tts.VoiceRole
import java.security.MessageDigest

internal const val READER_ADAPTIVE_VOICE_VERSION = 1
internal const val READER_MAX_CATALOG_VOICES = 128
internal const val READER_LIVE_ONLY_OFFLINE_RECIPE = "live-only"

private fun adaptiveId(value: String): Boolean = value.length in 1..256 && value.all { it in '!'..'~' }

internal data class ReaderAdaptiveCatalog(
    val live: Map<String, ReaderVoice>,
    val offline: Map<String, ReaderVoice>,
    val offlineRecipe: String?,
) {
    fun choices(): ReaderVerifiedVoiceCatalog? {
        if (live.isEmpty()) return null
        val aggregate = offlineRecipe ?: READER_LIVE_ONLY_OFFLINE_RECIPE
        val records = live.keys.sorted().map { id ->
            val l = live.getValue(id)
            val o = if (offlineRecipe != null) offline[id] else null
            if (o != null) {
                ReaderServerVoiceChoice(id, l.recipe, o.recipe, l.sampleRate, o.sampleRate)
            } else {
                ReaderServerVoiceChoice(id, l.recipe, READER_LIVE_ONLY_OFFLINE_RECIPE, l.sampleRate, l.sampleRate)
            }
        }
        if (records.isEmpty()) return null
        return ReaderVerifiedVoiceCatalog(records, aggregate)
    }
}

internal data class ReaderServerVoiceChoice(val id: String, val liveRecipe: String, val offlineRecipe: String, val liveRate: Int, val offlineRate: Int) {
    val supportsOffline: Boolean get() = offlineRecipe != READER_LIVE_ONLY_OFFLINE_RECIPE

    init {
        require(listOf(id, liveRecipe, offlineRecipe).all(::adaptiveId))
        require(liveRate in 8_000..96_000 && offlineRate in 8_000..96_000)
    }
}

internal data class ReaderVerifiedVoiceCatalog(val voices: List<ReaderServerVoiceChoice>, val offlineRecipe: String) {
    init {
        require(voices.size in 1..READER_MAX_CATALOG_VOICES && voices.map(ReaderServerVoiceChoice::id).toSet().size == voices.size)
        require(adaptiveId(offlineRecipe))
    }

    fun plan(ids: List<String>): ReaderAdaptivePlan? {
        if (ids.size != 3) return null
        val chosen = ids.map { id -> voices.firstOrNull { it.id == id } ?: return null }
        if (chosen.map { it.liveRate }.toSet().size != 1) return null
        val allOffline = offlineRecipe != READER_LIVE_ONLY_OFFLINE_RECIPE && chosen.all { it.supportsOffline }
        if (allOffline && chosen.map { it.offlineRate }.toSet().size != 1) return null
        val planOfflineRecipes = if (allOffline) chosen.map { it.offlineRecipe } else List(3) { READER_LIVE_ONLY_OFFLINE_RECIPE }
        val planOfflineRecipe = if (allOffline) offlineRecipe else READER_LIVE_ONLY_OFFLINE_RECIPE
        val planOfflineRate = if (allOffline) chosen.first().offlineRate else chosen.first().liveRate
        return ReaderAdaptivePlan(ids.toList(), chosen.map { it.liveRecipe }, planOfflineRecipes,
            planOfflineRecipe, chosen.first().liveRate, planOfflineRate)
    }

    fun encode(): String = buildString {
        append(offlineRecipe)
        for (voice in voices) append('\t').append(voice.id).append('\t').append(voice.liveRecipe)
            .append('\t').append(voice.offlineRecipe).append('\t').append(voice.liveRate).append('\t').append(voice.offlineRate)
    }

    companion object {
        fun decode(text: String?): ReaderVerifiedVoiceCatalog? = runCatching {
            val all = requireNotNull(text).split('\t')
            require(all.size in 6..(1 + 5 * READER_MAX_CATALOG_VOICES) && (all.size - 1) % 5 == 0)
            ReaderVerifiedVoiceCatalog(all.drop(1).chunked(5).map {
                ReaderServerVoiceChoice(it[0], it[1], it[2], it[3].toInt(), it[4].toInt())
            }, all[0])
        }.getOrNull()
    }
}

/** Immutable negotiated endpoint metadata, with independent live and offline recipes. */
internal data class ReaderAdaptivePlan(
    val voiceIds: List<String>,
    val liveRecipes: List<String>,
    val offlineRecipes: List<String>,
    val offlineRecipe: String,
    val liveRate: Int,
    val offlineRate: Int,
) {
    init {
        require(voiceIds.size == 3 && liveRecipes.size == 3 && offlineRecipes.size == 3)
        require((voiceIds + liveRecipes + offlineRecipes + offlineRecipe).all(::adaptiveId))
        require(liveRate in 8_000..96_000 && offlineRate in 8_000..96_000)
    }

    val isSingle: Boolean get() = voiceIds.all { it == voiceIds.first() }

    /** R846: True when live playback selection (voices, live recipes, live rate) matches regardless of aggregate offline catalog recipe refreshes. */
    fun matchesLivePlaybackSelection(other: ReaderAdaptivePlan?): Boolean =
        other != null && voiceIds == other.voiceIds && liveRecipes == other.liveRecipes && liveRate == other.liveRate
    val supportsOffline: Boolean
        get() = offlineRecipe != READER_LIVE_ONLY_OFFLINE_RECIPE &&
            offlineRecipes.none { it == READER_LIVE_ONLY_OFFLINE_RECIPE }

    fun encode() = (voiceIds + liveRecipes + offlineRecipes + listOf(offlineRecipe, liveRate.toString(), offlineRate.toString()))
        .joinToString("\t")

    /** Offline playback identity bound only to selected per-role voices, recipes and output rate (independent of unrelated catalog additions). */
    private fun encodePlaybackIdentity() = (voiceIds + offlineRecipes + listOf(offlineRate.toString()))
        .joinToString("\t")

    val cacheFingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(encodePlaybackIdentity().toByteArray(Charsets.US_ASCII)).readerHex()

    /** Legacy fingerprint including aggregate catalog offlineRecipe for backward-compatible lookup of already-downloaded WAVs. */
    val legacyCacheFingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(encode().toByteArray(Charsets.US_ASCII)).readerHex()

    fun catalog(caps: ReaderCapabilities, flash: Boolean, offline: Boolean = false): ReaderAdaptiveCatalog? {
        val candidates = if (flash) listOf(caps.adaptiveFlashSr, caps.mixedFlashVoices)
            else listOf(caps.adaptive, caps.mixedVoices)
        val exact = if (offlineRecipe != READER_LIVE_ONLY_OFFLINE_RECIPE) {
            candidates.firstOrNull { it?.offlineRecipe == offlineRecipe }
        } else null
        if (exact != null || offline) return exact
        // R394 / R389: For live Play, allow matching any compatible catalog where every selected
        // role's voice ID, live recipe, sample rate and prepared-text mode still match exactly.
        return candidates.filterNotNull().firstOrNull { cat ->
            voiceIds.indices.all { i ->
                val voice = cat.live[voiceIds[i]]
                voice != null && voice.acceptsPreparedText &&
                    voice.recipe == liveRecipes[i] && voice.sampleRate == liveRate
            }
        }
    }

    fun verify(caps: ReaderCapabilities, offline: Boolean, flash: Boolean = false) {
        if (offline && !supportsOffline) {
            throw ReaderApiException(ReaderApiProblem.ADAPTIVE_UNAVAILABLE)
        }
        val catalog = catalog(caps, flash, offline = offline) ?: throw ReaderApiException(
            if (if (flash) caps.adaptiveFlashSr == null && caps.mixedFlashVoices == null
                else caps.adaptive == null && caps.mixedVoices == null) ReaderApiProblem.ADAPTIVE_UNAVAILABLE
            else ReaderApiProblem.RECIPE_CHANGED
        )
        val entries = if (offline) catalog.offline else catalog.live
        val recipes = if (offline) offlineRecipes else liveRecipes
        val rate = if (offline) offlineRate else liveRate
        if (offline && (catalog.offlineRecipe != offlineRecipe ||
                (caps.offline == null || flash && rate != READER_FLASH_SR_RATE)) ||
            voiceIds.indices.any { i ->
                val voice = entries[voiceIds[i]]
                voice == null || !voice.acceptsPreparedText || voice.recipe != recipes[i] || voice.sampleRate != rate
            }
        ) throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
    }

    fun segments(raw: String, maxPoints: Int, offline: Boolean, stressify: (String) -> String): List<ReaderAdaptiveSegment> {
        val recipes = if (offline) offlineRecipes else liveRecipes
        if (isSingle) return readerNarrationSegments(raw, maxPoints, stressify).map {
            ReaderAdaptiveSegment(it, voiceIds.first(), recipes.first())
        }
        return AdaptiveVoiceRouter.segmentParagraph(raw).flatMap { segment ->
            val role = when (segment.role) { VoiceRole.NARRATOR -> 0; VoiceRole.SYSTEM -> 1; VoiceRole.DIALOGUE -> 2 }
            readerNarrationSegments(segment.text, maxPoints, stressify).map {
                ReaderAdaptiveSegment(it, voiceIds[role], recipes[role])
            }
        }
    }

    companion object {
        fun decode(text: String?): ReaderAdaptivePlan? = runCatching {
            val fields = requireNotNull(text).split('\t')
            require(fields.size == 12)
            ReaderAdaptivePlan(fields.subList(0, 3), fields.subList(3, 6), fields.subList(6, 9), fields[9],
                fields[10].toInt(), fields[11].toInt())
        }.getOrNull()
    }
}

internal data class ReaderAdaptiveSegment(val text: String, val voice: String, val recipe: String)

/** Voice-only receipt complements the independent full prepared request hash. */
internal fun readerVoicePlanSha(chapterId: Int, blocks: List<Pair<Int, List<ReaderAdaptiveSegment>>>): String {
    val value = buildString {
        append("holos-adaptive-voice-plan-v1\n")
        for ((id, segments) in blocks) segments.forEachIndexed { index, segment ->
            append(chapterId).append('\t').append(id).append('\t').append(index).append('\t')
                .append(segment.voice).append('\t').append(segment.recipe).append('\n')
        }
    }
    return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII)).readerHex()
}
