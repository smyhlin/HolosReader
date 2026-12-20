package com.holos.reader.remote

import com.holos.reader.epub.ReaderBlock
import com.holos.reader.tts.NarrationPlan
import com.holos.reader.tts.OfflineAudioCache
import com.holos.reader.tts.OfflineStorageManager
import com.holos.reader.tts.OfflineTimingSidecar
import com.holos.reader.tts.TtsDiagnostics
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/**
 * R663: Under metered Data Saver, when the selected native offline profile does not support Ogg Opus
 * (e.g. single-voice Supertonic 44.1 kHz) but the server advertises a verified 48 kHz Opus-capable
 * mixedVoiceCatalog offline profile covering every selected role, prefer the Opus-capable mixed
 * offline plan so Save Audio downloads Ogg Opus instead of failing with OPUS_DATA_SAVER_BLOCKED.
 */
internal fun resolveOfflineAdaptivePlanForTransport(
    capabilities: ReaderCapabilities,
    offline: ReaderOfflineVoice,
    adaptivePlan: ReaderAdaptivePlan?,
    flashSr: ReaderFlashSrProfile?,
    narrationControl: ReaderNarrationControl? = null,
    liveTransportPolicy: LiveTransportPolicy,
    networkCost: NetworkCost,
    deviceHasOpusDecoder: Boolean,
): ReaderAdaptivePlan? {
    if (flashSr != null) return adaptivePlan
    if (liveTransportPolicy != LiveTransportPolicy.DATA_SAVER ||
        networkCost == NetworkCost.UNMETERED_WIFI ||
        !deviceHasOpusDecoder
    ) {
        return adaptivePlan
    }
    fun supportsOpus(voice: ReaderVoice?): Boolean =
        voice != null && voice.supportsOggOpus && (voice.sampleRate == 24000 || voice.sampleRate == 48000)

    val currentAllOpus = if (adaptivePlan != null) {
        val currentCatalog = adaptivePlan.catalog(capabilities, flash = false, offline = true)
        currentCatalog != null && adaptivePlan.voiceIds.all { id -> supportsOpus(currentCatalog.offline[id]) }
    } else {
        supportsOpus(offline.voice)
    }
    if (currentAllOpus) return adaptivePlan

    val mixed = capabilities.mixedVoices ?: return adaptivePlan
    val targetIds = adaptivePlan?.voiceIds ?: List(3) { offline.voice.voice }
    val mixedPlan = mixed.choices()?.plan(targetIds) ?: return adaptivePlan
    if (!mixedPlan.supportsOffline) return adaptivePlan
    if (!targetIds.all { id ->
            val v = mixed.offline[id]
            v != null && v.acceptsPreparedText && supportsOpus(v)
        }
    ) {
        return adaptivePlan
    }
    if (narrationControl?.isActive == true) {
        val controlCap = effectiveNarrationControlsCapability(
            capabilities, mixedPlan, flashSr = null, includeOffline = true,
        )
        if (controlCap == null || controlCap.recipe != narrationControl.recipe || !controlCap.supports(narrationControl)) {
            return adaptivePlan
        }
    }
    return mixedPlan
}

internal enum class ReaderChapterArtifact(val nameOnServer: String, val maxBytes: Long) {
    WAV("chapter.wav", 256L * 1024 * 1024 + 44),
    INDEX("chapter.wav.idx", 256L * 1024),
    READY("chapter.wav.ready", 4096);

    fun serverFileName(audioFormat: LiveAudioFormat): String =
        if (this == WAV && audioFormat == LiveAudioFormat.OGG_OPUS) "chapter.ogg" else nameOnServer
}

// Native terminal jobs can expire while a large audio response still holds its download lease.
internal val readerRequiredArtifactOrder = listOf(ReaderChapterArtifact.INDEX, ReaderChapterArtifact.READY, ReaderChapterArtifact.WAV)

private fun verifyOfflineNarrationControl(
    capabilities: ReaderCapabilities,
    offline: ReaderOfflineVoice,
    adaptivePlan: ReaderAdaptivePlan?,
    flashSr: ReaderFlashSrProfile?,
    control: ReaderNarrationControl?,
) {
    if (control?.isActive != true) return
    val plan = flashSr?.combinedPlan ?: adaptivePlan
    if (plan != null) {
        val catalog = checkNotNull(plan.catalog(capabilities, flash = flashSr != null, offline = true))
        for (voice in plan.voiceIds) verifyNarrationControlSupport(catalog.offline.getValue(voice), control)
    } else {
        val voice = if (flashSr != null) capabilities.flashSrOfflineVoice else offline.voice
        verifyNarrationControlSupport(
            voice ?: throw ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE),
            control,
        )
    }
}

internal enum class ReaderJobFailure(val wireValue: String) {
    STAGE_UNAVAILABLE("stage_unavailable"),
    SYNTHESIS_FAILED("synthesis_failed"),
    NO_SPEECH("no_speech"),
    EMOTION_PACING_FAILED("emotion_pacing_failed"),
    EMOTION_RECEIPT_FAILED("emotion_receipt_failed"),
    OUTPUT_LIMIT("output_limit"),
    ARTIFACT_WRITE_FAILED("artifact_write_failed"),
    ARTIFACT_PUBLISH_FAILED("artifact_publish_failed"),
}

internal data class ReaderJobProgress(
    val completed: Int, val ready: Boolean, val terminal: Boolean, val failure: ReaderJobFailure?,
)

internal enum class ReaderSaveStage { DISCOVER, PREPARE, SUBMIT, POLL, WAV, INDEX, READY, VALIDATE, PUBLISH }
internal enum class ReaderSaveOutcome { START, READY, CANCELLED, FAILED }

internal enum class ReaderSaveProblem {
    NOT_ADVERTISED, EMPTY, BLOCK_LIMIT, SEGMENT_LIMIT, BYTE_LIMIT, CONSENT, SETTINGS_CHANGED, TIMED_OUT,
    JOB_STOPPED, JOB_LOST, INVALID_ARTIFACT, STORAGE, API, INVALID_CHAPTER,
}

internal class ReaderSaveException(
    val stage: ReaderSaveStage,
    val problem: ReaderSaveProblem,
    val limit: Int = 0,
    val api: ReaderApiException? = null,
    val jobFailure: ReaderJobFailure? = null,
) : IOException(problem.name)

internal class ReaderChapterJob(
    val chapterIndex: Int,
    blocks: List<ReaderBlock>,
    val speed: Float,
    capabilities: ReaderCapabilities,
    val offline: ReaderOfflineVoice,
    val adaptivePlan: ReaderAdaptivePlan? = null,
    val flashSr: ReaderFlashSrProfile? = null,
    contextualBlocks: Map<Int, List<PreparedStressOutputSegment>>? = null,
    val emotionPacing: ReaderEmotionProfile? = null,
    val audioFormat: LiveAudioFormat = LiveAudioFormat.PCM_S16LE,
    val narrationControl: ReaderNarrationControl? = null,
    segmentControlResolver: ((blockId: Int, segmentIndex: Int, text: String, voice: ReaderVoice) -> ReaderNarrationControl?)? = null,
    stressify: (String) -> String,
) {
    val id = UUID.randomUUID().toString().replace("-", "")
    val path get() = "/v1/jobs/$id"
    val recipe get() = flashSr?.offlineRecipe ?: adaptivePlan?.offlineRecipe ?: offline.voice.recipe
    val outputSampleRate get() = if (flashSr != null) READER_FLASH_SR_RATE else adaptivePlan?.offlineRate ?: offline.voice.sampleRate
    val blockIds = blocks.map { it.index }
    val preparedBlockTexts: Map<Int, String>
    val body: ByteArray
    val requestSha256: String
    val voicePlanSha256: String?
    val narrationControlsPlanSha256: String?
    val narrationControlsRecipe: String?

    init {
        fun reject(problem: ReaderSaveProblem, limit: Int = 0): Nothing =
            throw ReaderSaveException(ReaderSaveStage.PREPARE, problem, limit)
        require(chapterIndex >= 0 && speed in .5f..2.5f)
        if (blocks.isEmpty()) reject(ReaderSaveProblem.EMPTY)
        if (blocks.size > offline.maxBlocksPerChapter) reject(ReaderSaveProblem.BLOCK_LIMIT, offline.maxBlocksPerChapter)
        require(blockIds.first() >= 0 && blockIds.zipWithNext().all { it.first < it.second })
        requirePreparedText(offline.voice)
        require(adaptivePlan == null || flashSr == null)
        adaptivePlan?.verify(capabilities, offline = true)
        flashSr?.verify(capabilities, offline = true)
        verifyOfflineNarrationControl(capabilities, offline, adaptivePlan, flashSr, narrationControl)
        if (emotionPacing != null && (!emotionPacing.paragraphPacing || capabilities.emotion != emotionPacing))
            throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED, errorCode = "emotion_recipe_changed")
        val effectivePlan = flashSr?.combinedPlan ?: adaptivePlan
        val offlineCatalogVoices = effectivePlan?.catalog(capabilities, flashSr != null)?.offline
        val defaultOfflineVoice = if (flashSr != null) capabilities.flashSrOfflineVoice else offline.voice
        val maxSegCp = capabilities.maxTextCodePoints
        var anyActiveControl = false
        var baseControlRecipe: String? = null
        fun resolveControl(blockId: Int, segIdx: Int, text: String, voice: ReaderVoice?): ReaderNarrationControl? {
            val ctrl = (segmentControlResolver?.invoke(blockId, segIdx, text, voice ?: offline.voice) ?: narrationControl)
                ?.takeIf { it.isActive }
            if (ctrl != null) {
                verifyNarrationControlSupport(
                    voice ?: throw ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE),
                    ctrl,
                )
                anyActiveControl = true
                if (baseControlRecipe == null) baseControlRecipe = ctrl.recipe
                else if (baseControlRecipe != ctrl.recipe) throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
            }
            return ctrl
        }
        // R453: Assign effective controls before packing and never coalesce across an explicit breakMs > 0.
        fun packPlainSegments(raw: List<Pair<String, ReaderNarrationControl?>>): List<Pair<String, ReaderNarrationControl?>> {
            if (raw.size <= 1) return raw
            val out = ArrayList<Pair<String, ReaderNarrationControl?>>(raw.size)
            for (item in raw) {
                val (seg, ctrl) = item
                if (out.isEmpty()) {
                    out.add(item)
                } else {
                    val (prevText, prevCtrl) = out[out.lastIndex]
                    if (prevCtrl == ctrl && (prevCtrl?.breakMs ?: 0) == 0 &&
                        prevText.codePointCount(0, prevText.length) + 1 + seg.codePointCount(0, seg.length) <= maxSegCp
                    ) {
                        out[out.lastIndex] = "$prevText $seg" to ctrl
                    } else {
                        out.add(item)
                    }
                }
            }
            return out
        }
        fun packAdaptiveSegments(
            raw: List<Pair<ReaderAdaptiveSegment, ReaderNarrationControl?>>,
        ): List<Pair<ReaderAdaptiveSegment, ReaderNarrationControl?>> {
            if (raw.size <= 1) return raw
            val out = ArrayList<Pair<ReaderAdaptiveSegment, ReaderNarrationControl?>>(raw.size)
            for (item in raw) {
                val (seg, ctrl) = item
                if (out.isEmpty()) {
                    out.add(item)
                } else {
                    val (prevSeg, prevCtrl) = out[out.lastIndex]
                    if (prevSeg.voice == seg.voice && prevSeg.recipe == seg.recipe &&
                        prevCtrl == ctrl && (prevCtrl?.breakMs ?: 0) == 0 &&
                        prevSeg.text.codePointCount(0, prevSeg.text.length) + 1 +
                            seg.text.codePointCount(0, seg.text.length) <= maxSegCp
                    ) {
                        out[out.lastIndex] = prevSeg.copy(text = "${prevSeg.text} ${seg.text}") to ctrl
                    } else {
                        out.add(item)
                    }
                }
            }
            return out
        }

        val blockControls = ArrayList<Pair<Int, List<ReaderNarrationControl?>>>(blocks.size)
        val adaptiveBlocks = effectivePlan?.let { plan ->
            blocks.map { block ->
                val rawSegs = contextualBlocks?.getValue(block.index)?.map { segment ->
                    val role = segment.role.ordinal
                    ReaderAdaptiveSegment(segment.text, plan.voiceIds[role], plan.offlineRecipes[role])
                } ?: plan.segments(block.text, maxSegCp, offline = true, stressify)
                val controlledRaw = rawSegs.mapIndexed { segIdx, seg ->
                    val voice = checkNotNull(offlineCatalogVoices).getValue(seg.voice)
                    seg to resolveControl(block.index, segIdx, seg.text, voice)
                }
                val packed = packAdaptiveSegments(controlledRaw)
                if (packed.isEmpty()) reject(ReaderSaveProblem.INVALID_CHAPTER)
                if (packed.size > offline.maxSegmentsPerBlock) reject(ReaderSaveProblem.SEGMENT_LIMIT, offline.maxSegmentsPerBlock)
                blockControls.add(block.index to packed.map { it.second })
                block.index to packed.map { it.first }
            }
        }
        val plainBlocks = if (adaptiveBlocks == null) {
            blocks.map { block ->
                val rawSegs = contextualBlocks?.getValue(block.index)?.map { it.text }
                    ?: readerNarrationSegments(block.text, maxSegCp, stressify)
                val controlledRaw = rawSegs.mapIndexed { segIdx, segText ->
                    segText to resolveControl(block.index, segIdx, segText, defaultOfflineVoice)
                }
                val packed = packPlainSegments(controlledRaw)
                if (packed.isEmpty()) reject(ReaderSaveProblem.INVALID_CHAPTER)
                if (packed.size > offline.maxSegmentsPerBlock) reject(ReaderSaveProblem.SEGMENT_LIMIT, offline.maxSegmentsPerBlock)
                blockControls.add(block.index to packed.map { it.second })
                block.index to packed.map { it.first }
            }
        } else null

        voicePlanSha256 = adaptiveBlocks?.let { readerVoicePlanSha(chapterIndex, it) }
        if (anyActiveControl) {
            val planSha = readerNarrationControlsPlanSha(chapterIndex, blockControls)
            val baseRec = checkNotNull(baseControlRecipe)
            narrationControlsPlanSha256 = planSha
            narrationControlsRecipe = "$baseRec-${planSha.take(16)}"
        } else {
            narrationControlsPlanSha256 = null
            narrationControlsRecipe = null
        }

        val preparedTexts = HashMap<Int, String>(blocks.size)
        body = buildString {
            val mode = buildString {
                if (adaptiveBlocks != null) append(""","adaptiveVoiceVersion":$READER_ADAPTIVE_VOICE_VERSION""")
                emotionPacing?.let { append(""","emotionPacingRecipe":${readerJsonQuote(it.recipe)}""") }
                if (flashSr != null) append(""","audioAddonVersion":$READER_AUDIO_ADDON_VERSION,"audioAddons":["$READER_FLASH_SR"]""")
                if (audioFormat == LiveAudioFormat.OGG_OPUS) append(""","audioFormat":"${audioFormat.wireName}"""")
                if (anyActiveControl) {
                    append(""","narrationControlsVersion":$READER_NARRATION_CONTROLS_VERSION,"narrationControlsRecipe":${readerJsonQuote(checkNotNull(baseControlRecipe))}""")
                }
            }
            append("""{"config":{"recipe":${readerJsonQuote(recipe)},"speed":$speed,"textMode":"$READER_PREPARED_TEXT_MODE"$mode},"chapters":[{"id":$chapterIndex,"blocks":[""")
            blocks.forEachIndexed { i, block ->
                if (i != 0) append(',')
                append("""{"id":${block.index},""")
                val controls = blockControls[i].second
                if (adaptiveBlocks != null) {
                    val segs = adaptiveBlocks[i].second
                    preparedTexts[block.index] = segs.joinToString(" ") { it.text }
                    append("\"segments\":[")
                    segs.forEachIndexed { segIdx, seg ->
                        if (segIdx != 0) append(',')
                        val ctrl = controls[segIdx]
                        append("""{"text":${readerJsonQuote(seg.text)},"voice":${readerJsonQuote(seg.voice)},"recipe":${readerJsonQuote(seg.recipe)}""")
                        if (ctrl != null) append(""","narrationControl":${ctrl.toJsonObject()}""")
                        append('}')
                    }
                    append(']')
                } else {
                    val segments = checkNotNull(plainBlocks)[i].second
                    preparedTexts[block.index] = segments.joinToString(" ")
                    if (segments.size == 1) {
                        append("\"text\":").append(readerJsonQuote(segments.first()))
                        controls.firstOrNull()?.let { ctrl ->
                            append(""","narrationControl":${ctrl.toJsonObject()}""")
                        }
                    } else {
                        append("\"segments\":[")
                        segments.forEachIndexed { segIdx, segText ->
                            if (segIdx != 0) append(',')
                            val ctrl = controls[segIdx]
                            if (ctrl != null) {
                                append("""{"text":${readerJsonQuote(segText)},"narrationControl":${ctrl.toJsonObject()}}""")
                            } else {
                                append(readerJsonQuote(segText))
                            }
                        }
                        append(']')
                    }
                }
                append('}')
                // UTF-8 uses at least one byte per UTF-16 code unit for valid text.
                if (length > offline.maxRequestBytes) reject(ReaderSaveProblem.BYTE_LIMIT, offline.maxRequestBytes)
            }
            append("]}]}")
        }.toByteArray(Charsets.UTF_8)
        preparedBlockTexts = preparedTexts
        if (body.size > offline.maxRequestBytes) reject(ReaderSaveProblem.BYTE_LIMIT, offline.maxRequestBytes)
        requestSha256 = sha256(body)
    }
}

internal fun ByteArray.readerHex(): String = joinToString("") { "%02x".format(it) }
private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).readerHex()

internal val ReaderChapterArtifact.saveStage: ReaderSaveStage
    get() = when (this) {
        ReaderChapterArtifact.WAV -> ReaderSaveStage.WAV
        ReaderChapterArtifact.INDEX -> ReaderSaveStage.INDEX
        ReaderChapterArtifact.READY -> ReaderSaveStage.READY
    }

internal fun verifyPcmSavePolicy(policy: LiveTransportPolicy, cost: NetworkCost) {
    if (ReaderOpusNegotiator.chooseLiveFormat(policy, false, false, cost) is LiveFormatDecision.Blocked) {
        throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
    }
}

internal fun retryReaderSaveArtifact(
    artifact: ReaderChapterArtifact,
    checkActive: () -> Unit,
    sleepMs: (Long) -> Unit,
    download: () -> Unit,
) {
    var busy = 0
    var network = 0
    while (true) {
        checkActive()
        try {
            download()
            return
        } catch (_: ReaderLocalStorageException) {
            throw ReaderSaveException(artifact.saveStage, ReaderSaveProblem.STORAGE)
        } catch (error: ReaderApiException) {
            if (error.httpStatus == 404) throw ReaderSaveException(artifact.saveStage, ReaderSaveProblem.JOB_LOST, api = error)
            val delayMs = when {
                error.problem == ReaderApiProblem.BUSY && ++busy <= 6 ->
                    (error.retryAfterSeconds ?: 1).coerceIn(1, 5) * 1000L
                error.problem == ReaderApiProblem.NETWORK && ++network <= 2 -> 1000L
                else -> throw error
            }
            checkActive()
            sleepMs(delayMs)
        }
    }
}

internal fun launchReaderSaveRelease(task: () -> Unit) {
    Thread(task, "ReaderSaveDeferredRelease").apply { isDaemon = true }.start()
}

private enum class ReleaseStep { CANCEL, CONFIRM_TERMINAL, DELETE_TERMINAL, DONE }

internal fun releaseReaderSaveJob(
    knownTerminal: Boolean,
    delete: () -> Unit,
    isTerminal: () -> Boolean,
    launchDeferred: (() -> Unit) -> Unit,
    sleepMs: (Long) -> Unit,
) {
    var step = if (knownTerminal) ReleaseStep.DELETE_TERMINAL else ReleaseStep.CANCEL
    fun advance(): Boolean {
        try {
            when (step) {
                ReleaseStep.CANCEL -> {
                    delete()
                    step = ReleaseStep.CONFIRM_TERMINAL
                }
                ReleaseStep.CONFIRM_TERMINAL -> if (isTerminal()) step = ReleaseStep.DELETE_TERMINAL
                ReleaseStep.DELETE_TERMINAL -> {
                    delete()
                    step = ReleaseStep.DONE
                }
                ReleaseStep.DONE -> Unit
            }
        } catch (error: ReaderApiException) {
            if (error.httpStatus == 404 ||
                (error.problem != ReaderApiProblem.NETWORK && error.problem != ReaderApiProblem.BUSY)
            ) step = ReleaseStep.DONE
            return false
        } catch (_: InterruptedIOException) {
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            step = ReleaseStep.DONE
        }
        return true
    }

    // Transport cancellation of the Save itself must not cancel independent server cleanup.
    val interrupted = Thread.interrupted()
    try {
        if (!advance() || step == ReleaseStep.DONE) return
        repeat(3) { attempt ->
            if (attempt > 0) sleepMs(200L)
            if (!advance() || step == ReleaseStep.DONE) return
            if (step == ReleaseStep.DELETE_TERMINAL) {
                advance()
                return
            }
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
        if (step != ReleaseStep.DONE) {
            runCatching {
                launchDeferred {
                    runCatching retry@{
                        var delayMs = 500L
                        repeat(20) {
                            sleepMs(delayMs)
                            advance()
                            if (step == ReleaseStep.DONE) return@retry
                            delayMs = (delayMs * 2).coerceAtMost(2_000L)
                        }
                    }
                }
            }
        }
    }
}

/** Verified ordinary single-voice offline identity bound to a downloaded chapter generation. */
internal data class ReaderSingleVoiceProfile(
    val voiceId: String,
    val recipe: String,
    val sampleRate: Int,
) {
    init {
        require(voiceId.isNotBlank() && recipe.isNotBlank() && sampleRate in 8_000..96_000)
    }
}

internal data class PriorOfflineChapter(
    val wavFile: File,
    val recordedProfile: ReaderSingleVoiceProfile?,
    val isLegacyUnknown: Boolean,
)

/** Private immutable generations within the same directory as the local audio cache. */
internal class ReaderChapterCache(
    private val directory: File,
    private val bookId: String,
    val chapterIndex: Int,
    private val origin: ReaderOrigin,
    val speed: Float,
    blocks: List<ReaderBlock>,
    val adaptivePlan: ReaderAdaptivePlan? = null,
    val flashSr: ReaderFlashSrProfile? = null,
    private val pronunciationRevision: String? = null,
    val emotionPacing: ReaderEmotionProfile? = null,
    private val legacyAdaptiveFingerprint: String? = null,
    val narrationControl: ReaderNarrationControl? = null,
    val singleVoiceProfile: ReaderSingleVoiceProfile? = null,
    private val legacyFlashSrCacheKey: String? = null,
) {
    internal fun withAdaptivePlan(plan: ReaderAdaptivePlan): ReaderChapterCache = ReaderChapterCache(
        directory = directory,
        bookId = bookId,
        chapterIndex = chapterIndex,
        origin = origin,
        speed = speed,
        blocks = spoken,
        adaptivePlan = plan,
        flashSr = null,
        pronunciationRevision = pronunciationRevision,
        emotionPacing = emotionPacing,
        legacyAdaptiveFingerprint = null,
        narrationControl = narrationControl,
        singleVoiceProfile = null,
        legacyFlashSrCacheKey = null,
    )
    val spoken: List<ReaderBlock>
    private val prefix: String
    private val legacyPrefix: String
    private val legacyAdaptivePrefixes: List<String>
    private val legacyFlashSrPrefixes: List<String>
    private val ids: List<Int>

    init {
        require(adaptivePlan == null || flashSr == null)
        require(pronunciationRevision == null || pronunciationRevision.matches(Regex("[0-9a-f]{64}")))
        require(bookId.matches(Regex("[A-Za-z0-9_-]{1,128}")) && chapterIndex >= 0)
        val spokenIds = NarrationPlan.spokenBlockIds(blocks).toHashSet()
        spoken = blocks.filter { it.index in spokenIds }
        ids = spoken.map { it.index }
        fun cachePrefix(
            prepared: Boolean,
            adaptiveFingerprint: String? = adaptivePlan?.cacheFingerprint,
            flashSrKey: String? = flashSr?.cacheKey,
            flashSrLegacyTag: Boolean = false,
        ): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                hash.update(bytes)
            }
            add("reader-api-v1")
            if (prepared) {
                add(READER_PREPARED_TEXT_MODE)
                add(READER_PREPARATION_REVISION)
                pronunciationRevision?.let { add("pronunciation"); add(it) }
                adaptiveFingerprint?.let { add("adaptive-v1"); add(it) }
                flashSr?.let { profile ->
                    val key = flashSrKey ?: profile.cacheKey
                    val tag = if (!flashSrLegacyTag && profile.combinedPlan != null) "flashsr-v2" else "flashsr-v1"
                    add(tag); add(key)
                }
                emotionPacing?.let { add("emotion-pacing"); add(it.recipe) }
                narrationControl?.takeIf { it.isActive }?.let {
                    add(if ((it.breakMs ?: 0) > 0) "narration-controls-v2" else "narration-controls-v1")
                    add(it.cacheKey())
                }
            }
            add(origin.address)
            add(speed.toString())
            for (block in spoken) {
                add(block.index.toString())
                add(block.text)
            }
            return "${bookId}_ch${chapterIndex}_${hash.digest().readerHex().take(40)}"
        }
        prefix = cachePrefix(prepared = true)
        legacyPrefix = cachePrefix(prepared = false)
        legacyAdaptivePrefixes = if (adaptivePlan == null) emptyList() else buildList {
            add(cachePrefix(prepared = true, adaptiveFingerprint = adaptivePlan.legacyCacheFingerprint))
            if (legacyAdaptiveFingerprint != null && legacyAdaptiveFingerprint != adaptivePlan.legacyCacheFingerprint) {
                add(cachePrefix(prepared = true, adaptiveFingerprint = legacyAdaptiveFingerprint))
            }
        }
        legacyFlashSrPrefixes = if (flashSr?.combinedPlan == null) emptyList() else buildList {
            add(cachePrefix(prepared = true, flashSrKey = flashSr.legacyCacheKey, flashSrLegacyTag = true))
            if (legacyFlashSrCacheKey != null && legacyFlashSrCacheKey != flashSr.legacyCacheKey) {
                add(cachePrefix(prepared = true, flashSrKey = legacyFlashSrCacheKey, flashSrLegacyTag = true))
            }
        }
    }

    internal data class OfflineResolution(
        val current: File?,
        val prior: PriorOfflineChapter?,
    )

    private fun expectedSingleVoiceProfile(): ReaderSingleVoiceProfile? =
        if (adaptivePlan == null && flashSr == null) singleVoiceProfile else null

    private fun readyMarkers(): List<File> =
        directory.listFiles().orEmpty().filter { it.name.endsWith(".wav.ready") }

    private fun isValidWav(wav: File, validationCache: MutableMap<File, Boolean>): Boolean =
        validationCache.getOrPut(wav) { OfflineAudioCache.validate(wav, ids) != null }

    private fun findCurrent(
        markers: List<File>,
        validationCache: MutableMap<File, Boolean>,
    ): File? {
        val expectedSingle = expectedSingleVoiceProfile()
        fun findWithPrefix(key: String, requiredProfile: ReaderSingleVoiceProfile?): File? = markers.asSequence()
            .filter { it.name.length == key.length + 40 + ".wav.ready".length && it.name.startsWith(key) }
            .sortedByDescending(File::lastModified)
            .mapNotNull { marker ->
                if (requiredProfile != null && readRecordedSingleVoiceProfile(marker) != requiredProfile) {
                    return@mapNotNull null
                }
                File(directory, marker.name.removeSuffix(".ready")).takeIf {
                    isValidWav(it, validationCache)
                }
            }
            .firstOrNull()
        // Previously downloaded audio remains playable on the device without a network request.
        return findWithPrefix(prefix, expectedSingle)
            ?: legacyAdaptivePrefixes.firstNotNullOfOrNull { findWithPrefix(it, null) }
            ?: legacyFlashSrPrefixes.firstNotNullOfOrNull { findWithPrefix(it, null) }
            ?: if (expectedSingle == null && adaptivePlan == null && flashSr == null &&
                pronunciationRevision == null && emotionPacing == null && narrationControl?.isActive != true
            ) {
                findWithPrefix(legacyPrefix, null)
            } else null
    }

    private fun findPrior(
        markers: List<File>,
        currentMatch: File?,
        validationCache: MutableMap<File, Boolean>,
    ): PriorOfflineChapter? {
        val expectedSingle = expectedSingleVoiceProfile()
        val candidateKeys = buildList {
            add(prefix)
            addAll(legacyAdaptivePrefixes)
            addAll(legacyFlashSrPrefixes)
            if (adaptivePlan == null && flashSr == null && pronunciationRevision == null &&
                emotionPacing == null && narrationControl?.isActive != true
            ) {
                add(legacyPrefix)
            }
        }
        return markers.asSequence()
            .filter { marker ->
                candidateKeys.any { key ->
                    marker.name.length == key.length + 40 + ".wav.ready".length && marker.name.startsWith(key)
                }
            }
            .sortedByDescending(File::lastModified)
            .mapNotNull { marker ->
                val recorded = readRecordedSingleVoiceProfile(marker)
                if (expectedSingle != null && recorded == expectedSingle) {
                    return@mapNotNull null
                }
                val wav = File(directory, marker.name.removeSuffix(".ready"))
                if (wav == currentMatch || !isValidWav(wav, validationCache)) return@mapNotNull null
                PriorOfflineChapter(wav, recorded, isLegacyUnknown = recorded == null)
            }
            .firstOrNull()
    }

    fun find(): File? {
        if (ids.isEmpty()) return null
        return findCurrent(readyMarkers(), HashMap())
    }

    /**
     * Finds intact prior-recipe or legacy downloads for the same chapter/settings,
     * rejecting any generation whose recorded profile matches the current verified single-voice profile.
     */
    fun findPreviousOrLegacy(): PriorOfflineChapter? {
        if (ids.isEmpty()) return null
        val markers = readyMarkers()
        val validationCache = HashMap<File, Boolean>()
        val currentMatch = if (expectedSingleVoiceProfile() == null) findCurrent(markers, validationCache) else null
        return findPrior(markers, currentMatch, validationCache)
    }

    internal fun resolveOfflineChapters(includePrior: Boolean = true): OfflineResolution {
        if (ids.isEmpty()) return OfflineResolution(null, null)
        val markers = readyMarkers()
        val validationCache = HashMap<File, Boolean>()
        val current = findCurrent(markers, validationCache)
        val prior = if (includePrior) findPrior(markers, current, validationCache) else null
        return OfflineResolution(current, prior)
    }

    private fun readRecordedSingleVoiceProfile(readyFile: File): ReaderSingleVoiceProfile? = runCatching {
        val map = HashMap<String, String>()
        for (line in readyFile.readLines(Charsets.UTF_8)) {
            val eq = line.indexOf('=')
            if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
        }
        val voice = map["offlineVoice"]?.takeIf { it.isNotBlank() } ?: return null
        val recipe = map["offlineRecipe"]?.takeIf { it.isNotBlank() } ?: return null
        val rate = map["offlineSampleRate"]?.toIntOrNull()?.takeIf { it in 8_000..96_000 } ?: return null
        ReaderSingleVoiceProfile(voice, recipe, rate)
    }.getOrNull()

    fun publish(
        stagedWav: File,
        job: ReaderChapterJob,
        stagedRawTimingSidecar: File? = null,
        onValidated: () -> Unit = {},
        onCommit: (((() -> Unit) -> Boolean))? = null,
        checkActive: () -> Unit,
    ): File {
        require(job.chapterIndex == chapterIndex && job.blockIds == ids && job.speed == speed &&
            job.adaptivePlan == adaptivePlan && job.flashSr == flashSr && job.emotionPacing == emotionPacing &&
            job.narrationControl == narrationControl)
        val validated = OfflineAudioCache.validate(stagedWav, ids) ?: error("Invalid server audio artifacts")
        require(validated.sampleRate == job.outputSampleRate)
        val pauses = if (emotionPacing != null) READER_PACING_PAUSES_MS else setOf(job.offline.pauseMs)
        val pauseFrames = pauses.map { validated.sampleRate.toLong() * it / 1000L }.toSet()
        require(validated.entries.first().startSample == 0L)
        validated.entries.forEachIndexed { i, entry ->
            val next = validated.entries.getOrNull(i + 1)?.startSample ?: validated.totalSamples
            require(next - entry.startSample - entry.speechSamples in pauseFrames)
        }
        // A fresh path leaves the previous ready generation intact through any interruption.
        val generation = sha256((job.recipe + ":" + job.requestSha256 + ":" + job.id).toByteArray(Charsets.UTF_8)).take(40)
        // Optional versioned timing sidecar: validate & project to utf16_original; discard cleanly on any mismatch.
        val stagedSidecar = OfflineAudioCache.timingSidecarFileFor(stagedWav)
        var hasValidSidecar = false
        if (stagedRawTimingSidecar != null && stagedRawTimingSidecar.isFile) {
            val rawJson = runCatching { stagedRawTimingSidecar.readText(Charsets.UTF_8) }.getOrNull()
            val projected = rawJson?.let {
                OfflineTimingSidecar.parseAndProjectForSave(
                    rawJson = it,
                    validated = validated,
                    blocks = spoken,
                    preparedBlockTexts = job.preparedBlockTexts,
                    expectedGeneration = generation,
                )
            }
            if (projected != null) {
                hasValidSidecar = runCatching {
                    stagedSidecar.writeText(OfflineTimingSidecar.serialize(projected), Charsets.UTF_8)
                    true
                }.getOrElse {
                    runCatching { stagedSidecar.delete() }
                    false
                }
            }
        }
        onValidated()
        val target = File(directory, "$prefix$generation.wav")
        val lease = OfflineStorageManager.acquireWrite(target) ?: error("Audio cache is in use")
        var published = false
        lease.use {
            val targetIndex = OfflineAudioCache.indexFileFor(target)
            val targetSidecar = OfflineAudioCache.timingSidecarFileFor(target)
            val targetReady = OfflineAudioCache.readyFileFor(target)
            check(!target.exists() && !targetIndex.exists() && !targetReady.exists())
            try {
                checkActive()
                check(stagedWav.renameTo(target))
                check(OfflineAudioCache.indexFileFor(stagedWav).renameTo(targetIndex))
                if (hasValidSidecar) {
                    if (!stagedSidecar.renameTo(targetSidecar)) {
                        runCatching { targetSidecar.delete() }
                        runCatching { stagedSidecar.delete() }
                    }
                }
                checkActive()
                val stagedReady = OfflineAudioCache.readyFileFor(stagedWav)
                if (adaptivePlan == null && flashSr == null) {
                    val existing = stagedReady.readText(Charsets.UTF_8)
                    val suffix = buildString {
                        if (existing.isNotEmpty() && !existing.endsWith('\n')) append('\n')
                        append("offlineVoice=").append(job.offline.voice.voice).append('\n')
                        append("offlineRecipe=").append(job.offline.voice.recipe).append('\n')
                        append("offlineSampleRate=").append(job.offline.voice.sampleRate).append('\n')
                    }
                    stagedReady.writeText(existing + suffix, Charsets.UTF_8)
                }
                val publishReady = {
                    check(stagedReady.renameTo(targetReady))
                    published = true
                }
                if (onCommit != null) {
                    if (!onCommit(publishReady)) throw InterruptedIOException()
                } else {
                    publishReady()
                }
            } finally {
                if (!published) {
                    targetReady.delete()
                    targetSidecar.delete()
                    targetIndex.delete()
                    target.delete()
                }
            }
        }
        if (published) {
            // Retire older equivalent copies only after commit succeeds, skipping leased files (#788).
            val expectedProfile = if (adaptivePlan == null && flashSr == null) {
                Triple(job.offline.voice.voice, job.offline.voice.recipe, job.offline.voice.sampleRate.toString())
            } else {
                Triple("", "", "")
            }
            runCatching {
                OfflineStorageManager.retireEquivalentServerDuplicates(
                    publishedWav = target,
                    prefix = prefix,
                    expectedProfile = expectedProfile,
                    validated = validated,
                    ids = ids,
                )
            }
        }
        return target
    }

    fun stage(): File = Files.createTempDirectory(directory.toPath(), ".reader-audio-").toFile()

    fun stageWithLease(): Pair<File, OfflineStorageManager.Lease> =
        OfflineStorageManager.createAndAcquireStagingDir(directory, ".reader-audio-")
}

internal class ReaderChapterRender(
    private val api: ReaderApiV1,
    private val collectDiagnostics: Boolean = false,
    private val contextualStress: ReaderContextualStressSession? = null,
    private val transportPolicy: () -> LiveTransportPolicy = { api.defaultTransportPolicy() },
    private val isMeteredNetwork: (() -> Boolean)? = null,
    private val networkCost: () -> NetworkCost = { api.networkCost() },
    private val deviceHasOpusDecoder: () -> Boolean = { OggOpusLiveDecoder.isOpusDecoderAvailable() },
    private val decodeOggToWav: (File, File, Int, ReaderRequestCancellation) -> Unit = { ogg, wav, rate, cancel ->
        OggOpusLiveDecoder.decodeToWavFile(ogg, wav, rate, cancel, api::createOpusDecoderInstance)
    },
    private val deferredReleaseLauncher: (() -> Unit) -> Unit = ::launchReaderSaveRelease,
    private val deferredReleaseSleepMs: (Long) -> Unit = Thread::sleep,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val artifactNanoTime: () -> Long = System::nanoTime,
    private val stressify: (String) -> String,
) {
    enum class Phase { RENDERING, DOWNLOADING }

    fun render(
        cache: ReaderChapterCache,
        cancel: ReaderRequestCancellation,
        maySendText: () -> Boolean,
        onCommit: (((() -> Unit) -> Boolean))? = null,
        progress: (Phase, Int, Int) -> Unit,
    ): File {
        var stage = ReaderSaveStage.DISCOVER
        var stagingDir: File? = null
        var stagingLease: OfflineStorageManager.Lease? = null
        var submitted: ReaderChapterJob? = null
        var terminalJob = false
        val total = cache.spoken.size
        fun trace(result: ReaderSaveOutcome, failure: ReaderSaveException? = null) {
            if (TtsDiagnostics.ENABLED && collectDiagnostics) {
                TtsDiagnostics.readerSave(stage, result, failure?.problem, failure?.api?.problem,
                    failure?.api?.httpStatus ?: 0, total, failure?.limit ?: 0, failure?.jobFailure)
            }
        }
        fun enter(next: ReaderSaveStage) {
            stage = next
            trace(ReaderSaveOutcome.START)
        }
        fun checkActive() {
            cancel.check()
            if (!maySendText()) throw ReaderSaveException(stage, ReaderSaveProblem.CONSENT)
        }
        try {
            trace(ReaderSaveOutcome.START)
            checkActive()
            val capabilities = api.discover(cancel)
            val offline = capabilities.offline ?: throw ReaderSaveException(stage, ReaderSaveProblem.NOT_ADVERTISED)
            if (cache.adaptivePlan == null && cache.flashSr == null && cache.singleVoiceProfile != null) {
                val discovered = ReaderSingleVoiceProfile(offline.voice.voice, offline.voice.recipe, offline.voice.sampleRate)
                if (discovered != cache.singleVoiceProfile) {
                    throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED)
                }
            }
            // R667: Validate the approved offline recipe/voice/rate before substituting any mixed Opus transport.
            cache.flashSr?.verify(capabilities, offline = true)
            cache.adaptivePlan?.verify(capabilities, offline = true)
            val cost = isMeteredNetwork?.let { if (it()) NetworkCost.METERED else NetworkCost.UNMETERED_WIFI }
                ?: networkCost()
            val effectivePlan = resolveOfflineAdaptivePlanForTransport(
                capabilities = capabilities,
                offline = offline,
                adaptivePlan = cache.adaptivePlan,
                flashSr = cache.flashSr,
                narrationControl = cache.narrationControl,
                liveTransportPolicy = transportPolicy(),
                networkCost = cost,
                deviceHasOpusDecoder = deviceHasOpusDecoder(),
            )
            val effectiveCache = if (effectivePlan != null && effectivePlan != cache.adaptivePlan) {
                cache.withAdaptivePlan(effectivePlan)
            } else {
                cache
            }
            enter(ReaderSaveStage.PREPARE)
            contextualStress?.verify(capabilities)
            // Resolve the whole chapter before creating a job. A failed block submits no partial chapter.
            val contextualBlocks = contextualStress?.let { session ->
                requirePreparedText(offline.voice)
                if (effectiveCache.spoken.isEmpty()) throw ReaderSaveException(stage, ReaderSaveProblem.EMPTY)
                if (effectiveCache.spoken.size > offline.maxBlocksPerChapter) throw ReaderSaveException(
                    stage, ReaderSaveProblem.BLOCK_LIMIT, limit = offline.maxBlocksPerChapter,
                )
                effectiveCache.flashSr?.verify(capabilities, offline = true)
                effectiveCache.adaptivePlan?.verify(capabilities, offline = true)
                verifyOfflineNarrationControl(
                    capabilities, offline, effectiveCache.adaptivePlan, effectiveCache.flashSr, effectiveCache.narrationControl,
                )
                effectiveCache.spoken.associate { block ->
                    checkActive()
                    block.index to session.resolve(block.index, block.text, capabilities.maxTextCodePoints,
                        effectiveCache.flashSr?.combinedPlan ?: effectiveCache.adaptivePlan, cancel, maySendText)
                }
            }
            val serverSupportsOpus = offlineSupportsOggOpus(
                capabilities, offline, effectiveCache.adaptivePlan, effectiveCache.flashSr,
            )
            val finalCost = if (contextualStress != null) {
                isMeteredNetwork?.let { if (it()) NetworkCost.METERED else NetworkCost.UNMETERED_WIFI }
                    ?: networkCost()
            } else {
                cost
            }
            val formatDecision = ReaderOpusNegotiator.chooseLiveFormat(
                policy = transportPolicy(),
                serverSupportsOpus = serverSupportsOpus,
                deviceHasOpusDecoder = deviceHasOpusDecoder(),
                networkCost = finalCost,
            )
            val audioFormat = when (formatDecision) {
                is LiveFormatDecision.Selected -> formatDecision.format
                is LiveFormatDecision.Blocked -> throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
            }
            val job = ReaderChapterJob(effectiveCache.chapterIndex, effectiveCache.spoken, effectiveCache.speed, capabilities, offline,
                effectiveCache.adaptivePlan, effectiveCache.flashSr, contextualBlocks, effectiveCache.emotionPacing, audioFormat,
                narrationControl = effectiveCache.narrationControl, stressify = stressify)
            val (directory, lease) = effectiveCache.stageWithLease()
            stagingDir = directory
            stagingLease = lease
            enter(ReaderSaveStage.SUBMIT)
            checkActive()
            submitted = job
            retryTransient(cancel) { api.submit(job, cancel, maySendText) }
            enter(ReaderSaveStage.POLL)
            val deadline = System.nanoTime() + 30L * 60L * 1_000_000_000L
            var completed = 0
            var consecutivePollErrors = 0
            val maxPollReconnectAttempts = 5
            while (true) {
                checkActive()
                if (System.nanoTime() - deadline >= 0) throw ReaderSaveException(stage, ReaderSaveProblem.TIMED_OUT)
                val state = try {
                    val s = api.chapterProgress(job, cancel)
                    consecutivePollErrors = 0
                    s
                } catch (e: ReaderApiException) {
                    // R356: 404 after job acceptance means server restarted or job expired.
                    if (e.httpStatus == 404) {
                        submitted = null
                        throw ReaderSaveException(stage, ReaderSaveProblem.JOB_LOST, api = e)
                    }
                    // R362: Give acknowledged jobs a bounded reconnect window through brief disconnects.
                    val retryable = e.problem == ReaderApiProblem.NETWORK || e.problem == ReaderApiProblem.BUSY
                    if (!retryable || ++consecutivePollErrors > maxPollReconnectAttempts) throw e
                    val waitMs = ((e.retryAfterSeconds ?: 1).coerceIn(1, 5)) * 1000L
                    cancel.check()
                    sleepMs(waitMs)
                    cancel.check()
                    continue
                }
                if (state.completed < completed) throw ReaderSaveException(stage, ReaderSaveProblem.INVALID_ARTIFACT)
                completed = state.completed
                terminalJob = state.terminal
                progress(Phase.RENDERING, completed, job.blockIds.size)
                if (state.ready) break
                if (state.terminal) throw ReaderSaveException(stage, ReaderSaveProblem.JOB_STOPPED, jobFailure = state.failure)
                sleepMs(700L)
            }
            var stagedRawTimingSidecar: File? = null
            var timingFetched = false
            val advertisedSidecar = (if (effectiveCache.flashSr != null) capabilities.flashSrOfflineVoice?.timing?.sidecar else null)
                ?: effectiveCache.adaptivePlan?.let { plan ->
                    plan.catalog(capabilities, flash = effectiveCache.flashSr != null, offline = true)?.let { cat ->
                        plan.voiceIds.mapNotNull { cat.offline[it]?.timing?.sidecar }
                            .takeIf { it.size == plan.voiceIds.size }
                            ?.distinct()
                            ?.singleOrNull()
                    }
                }
                ?: offline.voice.timing.sidecar
            for ((i, artifact) in readerRequiredArtifactOrder.withIndex()) {
                // R486: Fetch advertised optional timing after required metadata (INDEX/READY)
                // and before WAV/OGG so slow audio downloads cannot outlast the Server job lease.
                if (artifact == ReaderChapterArtifact.WAV && !timingFetched) {
                    timingFetched = true
                    if (advertisedSidecar != null) {
                        checkActive()
                        val rawSidecarFile = File(directory, "chapter.wav.timing.v1.json.raw")
                        val downloaded = try {
                            retryTransient(cancel) {
                                api.downloadOptionalTimingSidecar(job, advertisedSidecar, rawSidecarFile, cancel)
                            }
                        } catch (_: ReaderApiException) {
                            rawSidecarFile.delete()
                            false
                        }
                        if (downloaded && rawSidecarFile.isFile) {
                            stagedRawTimingSidecar = rawSidecarFile
                        }
                    }
                }
                enter(artifact.saveStage)
                checkActive()
                progress(Phase.DOWNLOADING, i, readerRequiredArtifactOrder.size)
                retryReaderSaveArtifact(artifact, ::checkActive, sleepMs) {
                    if (artifact == ReaderChapterArtifact.WAV && job.audioFormat == LiveAudioFormat.PCM_S16LE) {
                        val costNow = isMeteredNetwork?.let {
                            if (it()) NetworkCost.METERED else NetworkCost.UNMETERED_WIFI
                        } ?: networkCost()
                        verifyPcmSavePolicy(transportPolicy(), costNow)
                    }
                    api.downloadChapterArtifact(job, artifact, File(directory, artifact.serverFileName(job.audioFormat)),
                        cancel, nanoTime = artifactNanoTime)
                }
            }
            enter(ReaderSaveStage.VALIDATE)
            val stagedWav = File(directory, ReaderChapterArtifact.WAV.nameOnServer)
            if (job.audioFormat == LiveAudioFormat.OGG_OPUS) {
                val stagedOgg = File(directory, ReaderChapterArtifact.WAV.serverFileName(LiveAudioFormat.OGG_OPUS))
                val stagedIdx = File(directory, ReaderChapterArtifact.INDEX.nameOnServer)
                val stagedReady = File(directory, ReaderChapterArtifact.READY.nameOnServer)
                verifyCompressedSaveManifest(stagedReady, stagedOgg, stagedIdx)
                checkActive()
                try {
                    decodeOggToWav(stagedOgg, stagedWav, job.outputSampleRate, cancel)
                } catch (e: ReaderLocalStorageException) {
                    throw ReaderSaveException(stage, ReaderSaveProblem.STORAGE)
                }
            }
            return effectiveCache.publish(
                stagedWav, job,
                stagedRawTimingSidecar = stagedRawTimingSidecar,
                onValidated = { enter(ReaderSaveStage.PUBLISH) },
                onCommit = onCommit,
                checkActive = ::checkActive,
            ).also { trace(ReaderSaveOutcome.READY) }
        } catch (cancelled: InterruptedIOException) {
            trace(ReaderSaveOutcome.CANCELLED)
            throw cancelled
        } catch (cancelled: InterruptedException) {
            trace(ReaderSaveOutcome.CANCELLED)
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (error: Exception) {
            val failure = when {
                error is ReaderSaveException -> error
                error is ReaderLocalStorageException -> ReaderSaveException(stage, ReaderSaveProblem.STORAGE)
                !maySendText() -> ReaderSaveException(stage, ReaderSaveProblem.CONSENT)
                error is ReaderApiException -> ReaderSaveException(stage, ReaderSaveProblem.API, api = error)
                stage == ReaderSaveStage.VALIDATE -> ReaderSaveException(stage, ReaderSaveProblem.INVALID_ARTIFACT)
                error is IOException || stage == ReaderSaveStage.PUBLISH -> ReaderSaveException(stage, ReaderSaveProblem.STORAGE)
                else -> ReaderSaveException(stage, ReaderSaveProblem.INVALID_CHAPTER)
            }
            trace(ReaderSaveOutcome.FAILED, failure)
            throw failure
        } finally {
            runCatching { stagingDir?.deleteRecursively() }
            runCatching { stagingLease?.close() }
            submitted?.let { job ->
                releaseReaderSaveJob(
                    knownTerminal = terminalJob,
                    delete = { api.release(job) },
                    isTerminal = { api.chapterProgress(job, ReaderRequestCancellation()).terminal },
                    launchDeferred = deferredReleaseLauncher,
                    sleepMs = deferredReleaseSleepMs,
                )
            }
        }
    }

    private fun <T> retryTransient(cancel: ReaderRequestCancellation, action: () -> T): T {
        try {
            return action()
        } catch (error: ReaderApiException) {
            if (error.problem != ReaderApiProblem.NETWORK && error.problem != ReaderApiProblem.BUSY) throw error
            cancel.check()
            sleepMs(1000L)
            cancel.check()
            return action()
        }
    }

    private fun offlineSupportsOggOpus(
        capabilities: ReaderCapabilities,
        offline: ReaderOfflineVoice,
        adaptivePlan: ReaderAdaptivePlan?,
        flashSr: ReaderFlashSrProfile?,
    ): Boolean {
        val plan = flashSr?.combinedPlan ?: adaptivePlan
        if (plan != null) {
            val catalog = plan.catalog(capabilities, flash = flashSr != null, offline = true)?.offline ?: return false
            return plan.voiceIds.all { id -> catalog[id]?.supportsOggOpus == true }
        }
        if (flashSr != null) {
            return capabilities.flashSrOfflineVoice?.supportsOggOpus == true
        }
        return offline.voice.supportsOggOpus
    }

    private fun verifyCompressedSaveManifest(readyFile: File, oggFile: File, idxFile: File) {
        val map = HashMap<String, String>()
        for (line in readyFile.readLines(Charsets.UTF_8)) {
            val eq = line.indexOf('=')
            if (eq > 0) map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
        }
        require(map["audioFormat"] == LiveAudioFormat.OGG_OPUS.wireName) { "Manifest missing ogg_opus audioFormat" }
        require(map["audioFile"] == "chapter.ogg") { "Manifest missing chapter.ogg audioFile" }
        require(map["audioBytes"]?.toLongOrNull() == oggFile.length()) { "Manifest audioBytes mismatch" }
        require(map["audioSha256"] == sha256File(oggFile)) { "Manifest audioSha256 mismatch" }
        require(map["indexBytes"]?.toLongOrNull() == idxFile.length()) { "Manifest indexBytes mismatch" }
        require(map["indexSha256"] == sha256File(idxFile)) { "Manifest indexSha256 mismatch" }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().readerHex()
    }
}
