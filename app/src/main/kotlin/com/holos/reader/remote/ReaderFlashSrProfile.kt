package com.holos.reader.remote

internal const val READER_AUDIO_ADDON_VERSION = 1
internal const val READER_FLASH_SR = "flashsr"
internal const val READER_FLASH_SR_RATE = 48_000

/** A verified FlashSR recipe for both Play and Save: standalone primary or an explicit adaptive plan. */
internal data class ReaderFlashSrProfile(val voice: String, val liveRecipe: String, val offlineRecipe: String,
    val combinedPlan: ReaderAdaptivePlan? = null,
) {
    init {
        require(listOf(voice, liveRecipe, offlineRecipe).all { it.length in 1..256 && it.all { c -> c in '!'..'~' } })
        if (combinedPlan != null) {
            require(combinedPlan.liveRate == READER_FLASH_SR_RATE && combinedPlan.offlineRate == READER_FLASH_SR_RATE)
            require(voice == combinedPlan.voiceIds.first() && liveRecipe == combinedPlan.liveRecipes.first() &&
                offlineRecipe == combinedPlan.offlineRecipe)
        }
    }

    val supportsOffline: Boolean
        get() = offlineRecipe != READER_LIVE_ONLY_OFFLINE_RECIPE &&
            (combinedPlan == null || combinedPlan.supportsOffline)

    /**
     * R365: True when two FlashSR profiles represent the exact same selected roles, per-voice
     * live/offline recipes, sample rates and addon mode, independent of aggregate catalog digest.
     */
    fun sameEffectiveSelection(other: ReaderFlashSrProfile): Boolean {
        if (voice != other.voice || liveRecipe != other.liveRecipe) return false
        val a = combinedPlan
        val b = other.combinedPlan
        if (a == null && b == null) return offlineRecipe == other.offlineRecipe
        if (a == null || b == null) return false
        return a.voiceIds == b.voiceIds &&
            a.liveRecipes == b.liveRecipes &&
            a.offlineRecipes == b.offlineRecipes &&
            a.liveRate == b.liveRate &&
            a.offlineRate == b.offlineRate
    }

    fun encode(): String = combinedPlan?.let { "combined-v1\t" + it.encode() } ?: listOf(voice, liveRecipe, offlineRecipe).joinToString("\t")

    /**
     * R552: Offline playback cache key for combined FlashSR, bound only to selected per-role
     * voice IDs, offline recipes, sample rate, and the FlashSR add-on identity (independent of
     * aggregate catalog offlineRecipe churn when unrelated server voices are added/removed).
     */
    val cacheKey: String
        get() = combinedPlan?.let { "combined-v2\t$READER_FLASH_SR\t${it.cacheFingerprint}" } ?: encode()

    /** Pre-R552 legacy cache key (includes aggregate catalog offlineRecipe) for backward-compatible WAV lookup. */
    val legacyCacheKey: String
        get() = encode()
    fun liveDescriptor(capabilities: ReaderCapabilities): ReaderVoice {
        val advertised = if (combinedPlan == null) capabilities.flashSrLiveVoice
            else combinedPlan.catalog(capabilities, flash = true, offline = false)?.live?.get(voice)
        return advertised?.takeIf { it.voice == voice && it.recipe == liveRecipe && it.sampleRate == READER_FLASH_SR_RATE }
            ?: ReaderVoice(voice, liveRecipe, "remote", READER_FLASH_SR_RATE, true)
    }

    fun verify(capabilities: ReaderCapabilities, offline: Boolean = false) {
        if (combinedPlan != null) {
            combinedPlan.verify(capabilities, offline = false, flash = true)
            if (offline) {
                if (capabilities.offline == null || !supportsOffline) {
                    throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
                }
                combinedPlan.verify(capabilities, offline = true, flash = true)
            }
        } else {
            val advertised = capabilities.flashSr ?: throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            val liveVoice = capabilities.flashSrLiveVoice
            if (capabilities.live.voice != voice ||
                advertised.voice != voice ||
                advertised.liveRecipe != liveRecipe ||
                (liveVoice != null && (!liveVoice.acceptsPreparedText || liveVoice.sampleRate != READER_FLASH_SR_RATE))
            ) {
                throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            }
            if (offline) {
                val offlineVoice = capabilities.flashSrOfflineVoice
                if (capabilities.offline == null ||
                    !supportsOffline ||
                    !advertised.supportsOffline ||
                    advertised.offlineRecipe != offlineRecipe ||
                    (offlineVoice != null && (!offlineVoice.acceptsPreparedText || offlineVoice.sampleRate != READER_FLASH_SR_RATE))
                ) {
                    throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
                }
            }
        }
    }

    companion object {
        fun fromCombined(plan: ReaderAdaptivePlan) =
            ReaderFlashSrProfile(plan.voiceIds.first(), plan.liveRecipes.first(), plan.offlineRecipe, plan)

        fun decode(raw: String?): ReaderFlashSrProfile? = runCatching {
            val saved = requireNotNull(raw)
            if (saved.startsWith("combined-v1\t")) return fromCombined(requireNotNull(ReaderAdaptivePlan.decode(saved.substringAfter('\t'))))
            val parts = saved.split('\t')
            require(parts.size == 3)
            ReaderFlashSrProfile(parts[0], parts[1], parts[2])
        }.getOrNull()
    }
}

internal fun readerFlashCompatible(selected: ReaderAdaptivePlan?, profile: ReaderFlashSrProfile): Boolean =
    selected == null || selected.isSingle && selected.voiceIds.first() == profile.voice
