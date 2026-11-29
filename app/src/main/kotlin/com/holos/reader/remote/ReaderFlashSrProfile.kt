package com.holos.reader.remote

internal const val READER_AUDIO_ADDON_VERSION = 1
internal const val READER_FLASH_SR = "flashsr"
internal const val READER_FLASH_SR_RATE = 48_000

/** A verified single primary voice with the same FlashSR mode available in Play and Save. */
internal data class ReaderFlashSrProfile(val voice: String, val liveRecipe: String, val offlineRecipe: String) {
    init {
        require(listOf(voice, liveRecipe, offlineRecipe).all { it.length in 1..256 && it.all { c -> c in '!'..'~' } })
    }

    fun encode(): String = listOf(voice, liveRecipe, offlineRecipe).joinToString("\t")
    fun liveDescriptor(): ReaderVoice = ReaderVoice(voice, liveRecipe, "remote", READER_FLASH_SR_RATE, true)

    fun verify(capabilities: ReaderCapabilities) {
        if (capabilities.flashSr != this || capabilities.live.voice != voice || capabilities.offline == null) {
            throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
        }
    }

    companion object {
        fun decode(raw: String?): ReaderFlashSrProfile? = runCatching {
            val parts = requireNotNull(raw).split('\t')
            require(parts.size == 3)
            ReaderFlashSrProfile(parts[0], parts[1], parts[2])
        }.getOrNull()
    }
}

internal fun readerFlashCompatible(selected: ReaderAdaptivePlan?, profile: ReaderFlashSrProfile): Boolean =
    selected == null || selected.isSingle && selected.voiceIds.first() == profile.voice
