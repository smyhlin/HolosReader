package com.holos.reader.remote

import java.math.BigDecimal
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

internal const val READER_NARRATION_CONTROLS_VERSION = 1
internal const val READER_NARRATION_CONTROLS_RECIPE = "narration-controls-v1"
internal const val READER_NARRATION_CONTROLS_SOURCE = "explicit_authored"
internal const val READER_NARRATION_CONTROLS_PLAN_PREFIX = "holos-narration-controls-plan-v1\n"

private fun validControlId(value: String): Boolean =
    value.length in 1..256 && value.all { it in '!'..'~' }

/**
 * Capability-advertised structured narration controls (`narrationControls` v1)
 * parsed from a server voice descriptor in `/v1/capabilities`.
 */
internal data class ReaderNarrationControlsCapability(
    val version: Int = READER_NARRATION_CONTROLS_VERSION,
    val recipe: String = READER_NARRATION_CONTROLS_RECIPE,
    val supportsRate: Boolean,
    val rateMin: Double = 0.5,
    val rateMax: Double = 2.0,
    val effectiveSpeedMin: Double = 0.5,
    val effectiveSpeedMax: Double = 2.5,
    val supportsBreakMs: Boolean,
    val breakMinMs: Int = 0,
    val breakMaxMs: Int = 2000,
    val distinctFromAutomaticEmotion: Boolean = true,
    val precedence: String = "explicit_over_automatic",
) {
    init {
        require(version == READER_NARRATION_CONTROLS_VERSION)
        require(validControlId(recipe))
        require(supportsRate || supportsBreakMs)
        if (supportsRate) {
            require(rateMin.isFinite() && rateMax.isFinite() && rateMin in 0.5..2.0 && rateMax in rateMin..2.0)
            require(effectiveSpeedMin.isFinite() && effectiveSpeedMax.isFinite() &&
                effectiveSpeedMin in 0.5..2.5 && effectiveSpeedMax in effectiveSpeedMin..2.5)
        }
        if (supportsBreakMs) {
            require(breakMinMs >= 0 && breakMaxMs >= breakMinMs && breakMaxMs <= 10_000)
        }
    }

    fun supports(control: ReaderNarrationControl): Boolean {
        if (!control.isActive) return true
        control.rateMilli?.let { milli ->
            if (!supportsRate) return false
            val rate = milli / 1000.0
            if (rate < rateMin - 1e-9 || rate > rateMax + 1e-9) return false
        }
        control.breakMs?.let { ms ->
            if (!supportsBreakMs) return false
            if (ms !in breakMinMs..breakMaxMs) return false
        }
        return true
    }

    fun intersect(other: ReaderNarrationControlsCapability): ReaderNarrationControlsCapability? {
        if (version != other.version || recipe != other.recipe) return null
        val sharedRateMin = maxOf(rateMin, other.rateMin)
        val sharedRateMax = minOf(rateMax, other.rateMax)
        val sharedRate = supportsRate && other.supportsRate && sharedRateMin <= sharedRateMax
        val sharedBreakMin = maxOf(breakMinMs, other.breakMinMs)
        val sharedBreakMax = minOf(breakMaxMs, other.breakMaxMs)
        val sharedBreak = supportsBreakMs && other.supportsBreakMs && sharedBreakMin <= sharedBreakMax
        if (!sharedRate && !sharedBreak) return null
        return ReaderNarrationControlsCapability(
            version = version,
            recipe = recipe,
            supportsRate = sharedRate,
            rateMin = if (sharedRate) sharedRateMin else 0.5,
            rateMax = if (sharedRate) sharedRateMax else 2.0,
            effectiveSpeedMin = maxOf(effectiveSpeedMin, other.effectiveSpeedMin),
            effectiveSpeedMax = minOf(effectiveSpeedMax, other.effectiveSpeedMax),
            supportsBreakMs = sharedBreak,
            breakMinMs = if (sharedBreak) sharedBreakMin else 0,
            breakMaxMs = if (sharedBreak) sharedBreakMax else 2000,
            distinctFromAutomaticEmotion = distinctFromAutomaticEmotion && other.distinctFromAutomaticEmotion,
            precedence = precedence,
        )
    }

    fun encode(): String = listOf(
        version.toString(),
        recipe,
        if (supportsRate) "1" else "0",
        rateMin.toString(),
        rateMax.toString(),
        effectiveSpeedMin.toString(),
        effectiveSpeedMax.toString(),
        if (supportsBreakMs) "1" else "0",
        breakMinMs.toString(),
        breakMaxMs.toString(),
    ).joinToString("\t")

    companion object {
        fun decode(raw: String?): ReaderNarrationControlsCapability? = runCatching {
            val parts = requireNotNull(raw).split('\t')
            require(parts.size == 10)
            ReaderNarrationControlsCapability(
                version = parts[0].toInt(),
                recipe = parts[1],
                supportsRate = parts[2] == "1",
                rateMin = parts[3].toDouble(),
                rateMax = parts[4].toDouble(),
                effectiveSpeedMin = parts[5].toDouble(),
                effectiveSpeedMax = parts[6].toDouble(),
                supportsBreakMs = parts[7] == "1",
                breakMinMs = parts[8].toInt(),
                breakMaxMs = parts[9].toInt(),
            )
        }.getOrNull()

        fun fromMap(map: Map<*, *>?, expectedOperation: String? = null): ReaderNarrationControlsCapability? {
            if (map == null) return null
            return runCatching {
                val version = (map["version"] as? BigDecimal)?.intValueExact() ?: return null
                if (version != READER_NARRATION_CONTROLS_VERSION) return null
                val recipe = (map["recipe"] as? String)?.takeIf(::validControlId) ?: return null
                if (map["optIn"] != true) return null
                if (map["representation"] != "structured_json") return null
                if (map["source"] != READER_NARRATION_CONTROLS_SOURCE) return null
                val op = map["operation"] as? String
                if (expectedOperation != null && op != null && op != expectedOperation) return null
                val supported = (map["supported"] as? List<*>)?.filterIsInstance<String>()?.toSet() ?: return null
                val bounds = map["bounds"] as? Map<*, *> ?: return null

                var hasRate = false
                var rateMin = 0.5
                var rateMax = 2.0
                var effMin = 0.5
                var effMax = 2.5
                if ("rate" in supported) {
                    val rb = bounds["rate"] as? Map<*, *> ?: return null
                    val minVal = (rb["min"] as? BigDecimal)?.toDouble() ?: return null
                    val maxVal = (rb["max"] as? BigDecimal)?.toDouble() ?: return null
                    val eMin = (rb["effectiveSpeedMin"] as? BigDecimal)?.toDouble() ?: 0.5
                    val eMax = (rb["effectiveSpeedMax"] as? BigDecimal)?.toDouble() ?: 2.5
                    if (!minVal.isFinite() || !maxVal.isFinite() || minVal < 0.5 || maxVal > 2.0 || minVal > maxVal) return null
                    if (!eMin.isFinite() || !eMax.isFinite() || eMin < 0.5 || eMax > 2.5 || eMin > eMax) return null
                    hasRate = true
                    rateMin = minVal
                    rateMax = maxVal
                    effMin = eMin
                    effMax = eMax
                }

                var hasBreak = false
                var breakMin = 0
                var breakMax = 2000
                if ("breakMs" in supported) {
                    val bb = bounds["breakMs"] as? Map<*, *> ?: return null
                    val minVal = (bb["min"] as? BigDecimal)?.intValueExact() ?: return null
                    val maxVal = (bb["max"] as? BigDecimal)?.intValueExact() ?: return null
                    if (minVal < 0 || maxVal < minVal || maxVal > 10_000) return null
                    hasBreak = true
                    breakMin = minVal
                    breakMax = maxVal
                }

                if (!hasRate && !hasBreak) return null
                val distinct = map["distinctFromAutomaticEmotion"] as? Boolean ?: true
                val precedence = (map["precedence"] as? String)?.takeIf(::validControlId) ?: "explicit_over_automatic"
                ReaderNarrationControlsCapability(
                    version = version,
                    recipe = recipe,
                    supportsRate = hasRate,
                    rateMin = rateMin,
                    rateMax = rateMax,
                    effectiveSpeedMin = effMin,
                    effectiveSpeedMax = effMax,
                    supportsBreakMs = hasBreak,
                    breakMinMs = breakMin,
                    breakMaxMs = breakMax,
                    distinctFromAutomaticEmotion = distinct,
                    precedence = precedence,
                )
            }.getOrNull()
        }
    }
}

/**
 * Explicit structured narration control for a live segment or offline save block/segment.
 * Keeping both fields null preserves default behavior (no wire fields sent, unchanged cache identity).
 */
internal data class ReaderNarrationControl(
    val rateMilli: Int? = null,
    val breakMs: Int? = null,
    val recipe: String = READER_NARRATION_CONTROLS_RECIPE,
) {
    init {
        require(validControlId(recipe))
        rateMilli?.let { require(it in 500..2000) { "Narration rateMilli out of bounds: $it" } }
        breakMs?.let { require(it in 0..10_000) { "Narration breakMs out of bounds: $it" } }
    }

    val isActive: Boolean get() = rateMilli != null || breakMs != null
    val rate: Double? get() = rateMilli?.let { it / 1000.0 }

    fun toJsonObject(): String {
        require(isActive) { "Cannot serialize inactive ReaderNarrationControl" }
        return buildString {
            append('{')
            var first = true
            rateMilli?.let { milli ->
                append("\"rate\":")
                append(formatRateDecimal(milli))
                first = false
            }
            breakMs?.let { ms ->
                if (!first) append(',')
                append("\"breakMs\":")
                append(ms)
            }
            append('}')
        }
    }

    fun expectedLiveRecipe(baseRecipe: String = recipe): String = buildString {
        append(baseRecipe)
        rateMilli?.let { append("-r").append(it) }
        breakMs?.let { append("-b").append(it) }
    }

    fun cacheKey(): String = "$recipe:r=${rateMilli ?: "default"}:b=${breakMs ?: 0}"

    fun encode(): String = listOf(
        recipe,
        rateMilli?.toString() ?: "",
        breakMs?.toString() ?: "",
    ).joinToString("\t")

    companion object {
        fun of(rate: Double? = null, breakMs: Int? = null, recipe: String = READER_NARRATION_CONTROLS_RECIPE): ReaderNarrationControl? {
            val milli = rate?.let { (it * 1000.0).roundToInt() }
            if (milli == null && breakMs == null) return null
            return ReaderNarrationControl(rateMilli = milli, breakMs = breakMs, recipe = recipe)
        }

        fun decode(raw: String?): ReaderNarrationControl? = runCatching {
            val parts = requireNotNull(raw).split('\t')
            require(parts.size == 3)
            val recipe = parts[0]
            val milli = parts[1].takeIf { it.isNotEmpty() }?.toInt()
            val ms = parts[2].takeIf { it.isNotEmpty() }?.toInt()
            if (milli == null && ms == null) null
            else ReaderNarrationControl(rateMilli = milli, breakMs = ms, recipe = recipe)
        }.getOrNull()

        internal fun formatRateDecimal(milli: Int): String {
            val whole = milli / 1000
            val frac = (milli % 1000).toString().padStart(3, '0').trimEnd('0')
            return if (frac.isEmpty()) "$whole.0" else "$whole.$frac"
        }
    }
}

/**
 * Matches server `narration_controls_plan_digest()` in `gateway.cpp`:
 * `"holos-narration-controls-plan-v1\n"` followed by
 * `"<chapterId>\t<blockId>\t<segIndex>\t<rateMilli|default>\t<breakMs|0>\n"` for every segment.
 */
internal fun readerNarrationControlsPlanSha(
    chapterId: Int,
    blocks: List<Pair<Int, List<ReaderNarrationControl?>>>,
): String {
    val payload = buildString {
        append(READER_NARRATION_CONTROLS_PLAN_PREFIX)
        for ((blockId, controls) in blocks) {
            controls.forEachIndexed { segIdx, control ->
                append(chapterId).append('\t')
                    .append(blockId).append('\t')
                    .append(segIdx).append('\t')
                    .append(control?.rateMilli?.toString() ?: "default").append('\t')
                    .append(control?.breakMs ?: 0).append('\n')
            }
        }
    }
    return MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.US_ASCII)).readerHex()
}

internal fun verifyNarrationControlSupport(
    voice: ReaderVoice,
    control: ReaderNarrationControl?,
) {
    if (control == null || !control.isActive) return
    val cap = voice.narrationControls
        ?: throw ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE)
    if (cap.recipe != control.recipe) {
        throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
    }
    if (!cap.supports(control)) {
        throw ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE)
    }
}

internal fun effectiveNarrationControlsCapability(
    capabilities: ReaderCapabilities,
    adaptivePlan: ReaderAdaptivePlan? = null,
    flashSr: ReaderFlashSrProfile? = null,
    includeOffline: Boolean = true,
): ReaderNarrationControlsCapability? {
    val plan = flashSr?.combinedPlan ?: adaptivePlan
    val voices = buildList {
        if (plan != null) {
            val catalog = plan.catalog(capabilities, flashSr != null) ?: return null
            for (voiceId in plan.voiceIds.distinct()) {
                catalog.live[voiceId]?.let(::add) ?: return null
                if (includeOffline) {
                    catalog.offline[voiceId]?.let(::add) ?: return null
                }
            }
        } else if (flashSr != null) {
            capabilities.flashSrLiveVoice?.let(::add) ?: return null
            if (includeOffline) {
                capabilities.flashSrOfflineVoice?.let(::add) ?: return null
            }
        } else {
            add(capabilities.live)
            if (includeOffline) {
                capabilities.offline?.voice?.let(::add)
            }
        }
    }
    if (voices.isEmpty()) return null
    var acc = voices.first().narrationControls ?: return null
    for (i in 1 until voices.size) {
        val next = voices[i].narrationControls ?: return null
        acc = acc.intersect(next) ?: return null
    }
    return acc
}

internal fun formatNarrationControlSummary(
    control: ReaderNarrationControl?,
    isEnglish: Boolean,
): String {
    if (control == null || !control.isActive) {
        return if (isEnglish) "Default (off)" else "Типово (вимкнено)"
    }
    val parts = buildList {
        control.rate?.let { r ->
            add(String.format(Locale.US, if (isEnglish) "rate %.2f×" else "темп %.2f×", r))
        }
        control.breakMs?.let { ms ->
            add(if (isEnglish) "break ${ms} ms" else "пауза ${ms} мс")
        }
    }
    return parts.joinToString(" · ")
}
