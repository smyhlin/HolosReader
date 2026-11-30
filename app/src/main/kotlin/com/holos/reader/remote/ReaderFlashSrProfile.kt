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

    fun encode(): String = combinedPlan?.let { "combined-v1\t" + it.encode() } ?: listOf(voice, liveRecipe, offlineRecipe).joinToString("\t")
    fun liveDescriptor(capabilities: ReaderCapabilities): ReaderVoice {
        val advertised = if (combinedPlan == null) capabilities.flashSrLiveVoice
            else combinedPlan.catalog(capabilities, flash = true)?.live?.get(voice)
        return advertised?.takeIf { it.voice == voice && it.recipe == liveRecipe && it.sampleRate == READER_FLASH_SR_RATE }
            ?: ReaderVoice(voice, liveRecipe, "remote", READER_FLASH_SR_RATE, true)
    }

    fun verify(capabilities: ReaderCapabilities) {
        if (combinedPlan != null) {
            if (capabilities.offline == null) throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            combinedPlan.verify(capabilities, offline = false, flash = true)
            combinedPlan.verify(capabilities, offline = true, flash = true)
        } else if (capabilities.flashSr != this || capabilities.live.voice != voice || capabilities.offline == null) {
            throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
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
