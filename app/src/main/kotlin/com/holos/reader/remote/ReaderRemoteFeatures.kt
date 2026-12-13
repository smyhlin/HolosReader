package com.holos.reader.remote

/** One neutral early policy for Play, Save, settings and the playback worker. */
internal fun blocksRemotePlaybackForAdaptive(
    remoteActive: Boolean,
    localAdaptiveRequested: Boolean,
    explicitlyUseSingle: Boolean,
): Boolean = remoteActive && localAdaptiveRequested && !explicitlyUseSingle

internal fun ReaderServerSettings.needsExplicitSingleVoice(
    endpoint: ReaderServerSettings.Endpoint?,
): Boolean = blocksRemotePlaybackForAdaptive(
    remoteActive = endpoint != null && remoteVoicePlan(endpoint) == null,
    localAdaptiveRequested = endpoint != null && adaptiveVoiceWasRequested(endpoint),
    explicitlyUseSingle = endpoint != null && singleVoiceWasChosen(endpoint),
)

internal fun ReaderServerSettings.needsFlashSrChoice(endpoint: ReaderServerSettings.Endpoint?): Boolean =
    endpoint != null && flashSrWasRequested(endpoint) && flashSrFor(endpoint) == null

internal fun remoteVoiceLocalKey(id: String): String = when {
    id == "holos-uk" -> "Speaker_84"
    id == "holos-uk-haska" -> "Гаська Шиян"
    id.startsWith("holos-uk-speaker") -> "Speaker_" + id.removePrefix("holos-uk-speaker")
    id.startsWith("supertonic-3-") -> id.removePrefix("supertonic-3-").uppercase(java.util.Locale.ROOT)
    else -> id
}

internal fun formatServerModelInventory(caps: ReaderCapabilities, isEnglish: Boolean): String {
    fun tr(uk: String, en: String) = if (isEnglish) en else uk
    val catalog = caps.adaptive
    val live = catalog?.live?.values?.takeIf { it.isNotEmpty() } ?: listOf(caps.live)
    val offline = catalog?.offline?.values?.takeIf { it.isNotEmpty() } ?: listOfNotNull(caps.offline?.voice)
    fun voiceDisplayName(voice: ReaderVoice): String {
        val model = voice.model ?: when {
            voice.voice.startsWith("holos-uk") -> "holos-tts"
            voice.voice.startsWith("supertonic-3-") -> "supertonic-3"
            else -> voice.backend
        }
        return when (model) {
            "holos-tts" -> {
                val recipe = voice.recipe.lowercase(java.util.Locale.ROOT)
                when {
                    recipe.startsWith("holos-int8-") || recipe.contains("-int8-") || recipe.endsWith("-int8") -> "Holos INT8"
                    recipe.startsWith("holos-fp32-") || recipe.contains("-fp32-") || recipe.endsWith("-fp32") -> "Holos FP32"
                    recipe.startsWith("holos-fp16-") || recipe.contains("-fp16-") || recipe.endsWith("-fp16") -> "Holos FP16"
                    else -> "Holos"
                }
            }
            "supertonic-3" -> "Supertonic 3"
            else -> model
        }
    }
    fun describe(voices: Collection<ReaderVoice>): String =
        voices.groupBy { voiceDisplayName(it) }.toSortedMap().entries.joinToString("\n\n") { (name, presets) ->
            val rates = presets.map { it.sampleRate }.distinct().sorted().joinToString(", ")
            "$name · $rates Hz\n" + presets.joinToString(", ") { it.voice }
        }

    val features = buildList {
        if (caps.mixedVoices != null) {
            add(tr("Змішані ролі (48 кГц): доступно", "Mixed-engine roles (48 kHz): available"))
        }
        if (caps.flashSr != null || caps.adaptiveFlashSr != null || caps.mixedFlashVoices != null) {
            add(tr("FlashSR (48 кГц): доступно", "FlashSR (48 kHz): available"))
        }
        caps.emotion?.let { emo ->
            val mode = if (emo.paragraphPacing) tr("INT8 (абзац)", "INT8 (paragraph)") else tr("FP16 (блок)", "FP16 (block)")
            add(tr("Динамічні емоції: $mode", "Dynamic Emotions: $mode"))
        }
        if (caps.contextualStress != null) {
            add(tr("Контекстні наголоси: доступно", "Contextual Stress: available"))
        }
        if (caps.live.supportsOggOpus) {
            add(tr("Ogg Opus (живий потік): доступно", "Ogg Opus (live stream): available"))
        }
        caps.live.narrationControls?.let { nc ->
            val names = buildList {
                if (nc.supportsRate) add("rate ${nc.rateMin}–${nc.rateMax}×")
                if (nc.supportsBreakMs) add("breakMs ${nc.breakMinMs}–${nc.breakMaxMs} ms")
            }.joinToString(", ")
            add(tr("Керування дикцією для відтворення (v${nc.version}): $names", "Live narration controls (v${nc.version}): $names"))
        }
    }

    return buildString {
        append(tr("Відтворення", "Play")).append('\n').append(describe(live))
        append("\n\n").append(tr("Зберегти аудіо", "Save Audio")).append('\n')
            .append(describe(offline).ifEmpty { tr("Недоступно", "Unavailable") })
        if (features.isNotEmpty()) {
            append("\n\n").append(tr("Можливості сервера", "Server Capabilities")).append('\n')
                .append(features.joinToString("\n") { "• $it" })
        }
    }
}
