package com.holos.reader.tts

import android.media.AudioTrack
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UkrainianStressifier
import com.holos.tts.FlashSrOnnx
import java.io.File
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Per-generation frame accounting so an obsolete producer/consumer/sync thread
 * cannot overwrite or corrupt counters belonging to a newer playback generation.
 */
internal class GenerationCounters {
    val producedFrames = AtomicLong(0L)
    val playedFrames = AtomicLong(0L)

    fun playableReserveMs(sampleRate: Int): Long {
        if (sampleRate <= 0) return 0L
        val queuedSamples = (producedFrames.get() - playedFrames.get()).coerceAtLeast(0L)
        return (queuedSamples * 1000L) / sampleRate.toLong()
    }
}

/**
 * Per-occurrence timing holder for live narration (#790).
 * Each produced live block occurrence gets a distinct instance so prefetching or repeating the
 * same block index cannot overwrite or clear the timing track of the currently audible occurrence.
 */
internal class LiveBlockTimingHolder(
    val occurrenceId: Long,
    val blockIndex: Int,
    initialTrack: BlockTimingTrack? = null,
) {
    @Volatile
    var track: BlockTimingTrack? = initialTrack
}

/** Ordered PCM & boundary packets passed from producer threads to the PCM consumer. */
internal sealed class PlaybackPacket {
    data class Audio(
        val blockIndex: Int,
        val samples: FloatArray,
        val liveTiming: LiveBlockTimingHolder? = null,
    ) : PlaybackPacket()
    data class BlockEnd(val blockIndex: Int, val speechFrames: Long) : PlaybackPacket()
    data object ChapterEnd : PlaybackPacket()
}

/**
 * Processes [PlaybackPacket.BlockEnd] strictly after its buffered PCM.
 * During starvation recovery the boundary stays queued behind prior audio; during startup
 * any buffered pass is flushed before clearing the last-enqueued block marker so an immediate
 * A–B repeat of the same block emits a fresh start marker.
 */
internal inline fun consumeBufferedBlockEnd(
    packet: PlaybackPacket.BlockEnd,
    recovering: Boolean,
    playbackStarted: Boolean,
    prebuffer: PlaybackPrefill<PlaybackPacket>,
    flushPrebuffer: () -> Boolean,
    resetLastEnqueuedBlock: () -> Unit,
): Boolean {
    if (recovering) {
        prebuffer.add(packet)
        return true
    }
    if (!playbackStarted && !flushPrebuffer()) return false
    resetLastEnqueuedBlock()
    return true
}

/** End of input alone never authorizes a chapter transition or consumes its sleep timer. */
internal enum class AudioDrainResult {
    STOPPED, OUTPUT_ERROR, DRAINED;

    inline fun dispatch(
        cancelled: Boolean,
        timer: SleepDeadlineTracker,
        onComplete: (stopForSleep: Boolean) -> Unit,
        onStopped: (outputError: Boolean) -> Unit,
    ) {
        if (!cancelled && this == DRAINED) {
            onComplete(timer.consumeChapterEnd())
        } else {
            onStopped(!cancelled && this == OUTPUT_ERROR)
        }
    }
}

/** Poll only while playback is active. Paused time never spends the no-progress budget. */
internal inline fun drainAudioTrack(
    writtenFrames: Long,
    sampleRate: Int,
    awaitPlayback: () -> Boolean,
    readPosition: () -> Long,
    waitForPoll: (Long) -> Unit,
): AudioDrainResult {
    // A consumer is launched only for speakable content. Empty input here is not a silent chapter.
    if (writtenFrames <= 0L) return AudioDrainResult.OUTPUT_ERROR
    val pollMs = 40L
    val pollFrames = sampleRate * pollMs / 1000L
    // Allow one polling interval of tail tolerance, but never discount the first interval
    // (a short seek may contain less than 40 ms of PCM in total).
    val target = maxOf(writtenFrames - pollFrames, minOf(writtenFrames, pollFrames))
    var lastPosition = -1L
    var stalledMs = 0L
    while (awaitPlayback()) {
        val position = try {
            readPosition()
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            return AudioDrainResult.OUTPUT_ERROR
        }
        if (position < 0L || position > writtenFrames) return AudioDrainResult.OUTPUT_ERROR
        if (position >= target) {
            return if (awaitPlayback()) AudioDrainResult.DRAINED else AudioDrainResult.STOPPED
        }
        if (position > lastPosition) {
            lastPosition = position
            stalledMs = 0L
        } else {
            stalledMs += pollMs
            if (stalledMs >= 1_500L) return AudioDrainResult.OUTPUT_ERROR
        }
        waitForPoll(pollMs)
    }
    return AudioDrainResult.STOPPED
}

/**
 * Generation-fenced ownership of the active output track and its sync worker (#538).
 * Prevents a cancelled consumer whose track finished constructing after a superseding seek
 * from overwriting or tearing down the newer session's track or sync worker.
 */
internal class TrackOwnershipCoordinator<T : Any>(
    val lock: Any = Any(),
) {
    @Volatile var currentTrack: T? = null
        private set
    @Volatile var syncWorker: Thread? = null
        private set

    inline fun publishTrack(
        isCurrent: () -> Boolean,
        track: T,
        onPublished: () -> Unit = {},
    ): Boolean = synchronized(lock) {
        if (!isCurrent()) return@synchronized false
        currentTrack = track
        onPublished()
        true
    }

    fun publishSyncWorker(
        isCurrent: () -> Boolean,
        track: T,
        worker: Thread,
    ): Boolean = synchronized(lock) {
        if (currentTrack !== track || !isCurrent()) return@synchronized false
        syncWorker = worker
        true
    }

    fun isOwner(track: T): Boolean = synchronized(lock) { currentTrack === track }

    fun interruptAndDetachSync(): Thread? = synchronized(lock) {
        val prev = syncWorker
        syncWorker = null
        prev?.interrupt()
        prev
    }

    fun releaseOwnership(track: T, worker: Thread? = null): Boolean = synchronized(lock) {
        if (worker != null && syncWorker === worker) {
            syncWorker = null
        }
        if (currentTrack === track) {
            currentTrack = null
            true
        } else {
            false
        }
    }
}

/** Minimal AudioTrack seam allowing deterministic JVM consumer tests without Robolectric/hardware. */
internal interface PcmAudioSink {
    val playState: Int
    val playbackHeadPosition: Int
    val underrunCount: Int
    fun play()
    fun pause()
    fun flush()
    fun stop()
    fun release()
    fun write(samples: FloatArray, offset: Int, count: Int): Int
    fun setVolume(gain: Float)
}

internal class AndroidAudioTrackSink(val track: AudioTrack) : PcmAudioSink {
    override val playState: Int get() = track.playState
    override val playbackHeadPosition: Int get() = track.playbackHeadPosition
    override val underrunCount: Int get() = track.underrunCount
    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun stop() = track.stop()
    override fun release() = track.release()
    override fun write(samples: FloatArray, offset: Int, count: Int): Int =
        track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
    override fun setVolume(gain: Float) {
        track.setVolume(gain)
    }
}

/**
 * FlashSR-off/on live synthesis producer loop shared by [TtsPlaybackController] and unit tests.
 *
 * Key invariants:
 * - Updates [counters.producedFrames] per emitted PCM chunk so [GenerationCounters.playableReserveMs]
 *   reflects real queued reserve mid-paragraph instead of lagging until block end.
 * - Prefetches emotion pacing strictly over [allowedSpokenIds] with A–B loop invalidation checks.
 * - Preserves paragraph-level emotion context and full [AdaptiveVoicePlan] / [AdaptiveEngineSet] role routing.
 * - Checks [isCurrent] before emitting chunks, pauses, and block/chapter boundaries.
 */
internal object LiveProducerLoop {
    const val ROLE_SWITCH_PAUSE_MS = 135
    const val PARAGRAPH_PAUSE_MS = 260

    data class BlockSummary(
        val blockIndex: Int,
        val speechFrames: Long,
        val pauseFrames: Long,
        val emotionId: Int?,
        val effectiveSpeed: Float,
        val pauseMs: Int,
    )

    private fun scheduleEmotionPrefetch(
        liveEmotion: LiveEmotionPacing,
        blocks: List<ReaderBlock>,
        currentIndex: Int,
        allowedSpokenIds: Set<Int>,
        hasHolos: Boolean,
        hasProducedAudio: Boolean,
        abLoopBounds: () -> Pair<Int, Int>,
    ) {
        val (loopStart, loopEnd) = abLoopBounds()
        val end = loopEnd.takeIf { loopStart >= 0 && it >= currentIndex } ?: blocks.lastIndex
        val stillRelevant = { abLoopBounds() == (loopStart to loopEnd) }
        if (!hasHolos) {
            val nextIdx = ((currentIndex + 1)..end.coerceAtMost(blocks.lastIndex))
                .firstOrNull { it in allowedSpokenIds && blocks[it].isSpeakable }
            if (nextIdx != null) {
                liveEmotion.prefetch(listOf(blocks[nextIdx].text), stillRelevant)
            }
        } else if (hasProducedAudio) {
            // Aim past the next block so slow inference has time to finish.
            val upcoming = ((currentIndex + 1)..end.coerceAtMost(blocks.lastIndex))
                .asSequence()
                .filter { it in allowedSpokenIds && blocks[it].isSpeakable }
                .take(2)
                .map { blocks[it].text }
                .toList()
            if (upcoming.isNotEmpty()) {
                liveEmotion.prefetch(upcoming.asReversed(), stillRelevant)
            }
        }
    }

    private inline fun nextBlockIndex(
        current: Int,
        blocks: List<ReaderBlock>,
        allowedSpokenIds: Set<Int>,
        loopIterationsWithoutSpeech: Int,
        abLoopBounds: () -> Pair<Int, Int>,
        clearAbLoop: () -> Unit,
        onLoopAdvance: (Int) -> Unit,
    ): Int {
        val (loopA, loopB) = abLoopBounds()
        if (loopA >= 0 && loopB >= loopA && current >= loopB) {
            val hasSpeakableInLoop = (loopA.coerceIn(0, blocks.lastIndex)..loopB.coerceIn(0, blocks.lastIndex))
                .any { it in allowedSpokenIds && blocks[it].isSpeakable }
            if (hasSpeakableInLoop && loopIterationsWithoutSpeech < 2) {
                onLoopAdvance(loopIterationsWithoutSpeech + 1)
                return loopA.coerceIn(0, blocks.lastIndex)
            }
            clearAbLoop()
        }
        return current + 1
    }

    internal fun createPipelinedStream(
        inputRate: Int,
        outputSampleRate: Int,
        isCurrent: () -> Boolean,
        enhanceWithDry: (FloatArray, FloatArray) -> FloatArray,
        counters: GenerationCounters,
        onProducedDelta: (Long) -> Unit = {},
        offerPacket: (PlaybackPacket) -> Unit,
        onWorkerBlockComplete: (blockIndex: Int, speechFrames: Long, startedAtMs: Long) -> Unit = { _, _, _ -> },
        onWorkerEnter: () -> Unit = {},
        onWorkerExit: () -> Unit = {},
    ): PipelinedFlashSrStream {
        var workerBlockIndex = -1
        var workerBlockSpeechFrames = 0L
        fun emitToQueue(blockIndex: Int, samples: FloatArray) {
            if (!isCurrent() || samples.isEmpty()) return
            workerBlockSpeechFrames += samples.size.toLong()
            counters.producedFrames.addAndGet(samples.size.toLong())
            onProducedDelta(samples.size.toLong())
            offerPacket(PlaybackPacket.Audio(blockIndex, samples))
        }
        return PipelinedFlashSrStream(
            inputRate = inputRate,
            isCancelled = { !isCurrent() },
            enhanceWithDry = enhanceWithDry,
            onOutput = { pcm, final ->
                if (final) HolosSafeSynthesizer.softClampAndFadeTail(pcm, fadeSamples = minOf(144, pcm.size))
                emitToQueue(workerBlockIndex, pcm)
            },
            onPassthrough = { samples ->
                emitToQueue(workerBlockIndex, samples)
            },
            onBlockBegin = { blockIdx, _ ->
                workerBlockIndex = blockIdx
                workerBlockSpeechFrames = 0L
            },
            onBlockBoundary = { blockIdx, startedAtMs ->
                val blockSpeech = workerBlockSpeechFrames
                if (isCurrent() && blockSpeech > 0L) {
                    val paraPause = FloatArray((outputSampleRate * PARAGRAPH_PAUSE_MS) / 1000)
                    counters.producedFrames.addAndGet(paraPause.size.toLong())
                    onProducedDelta(paraPause.size.toLong())
                    onWorkerBlockComplete(blockIdx, blockSpeech, startedAtMs)
                    offerPacket(PlaybackPacket.Audio(blockIdx, paraPause))
                    offerPacket(PlaybackPacket.BlockEnd(blockIdx, blockSpeech))
                }
                workerBlockSpeechFrames = 0L
            },
            onWorkerEnter = onWorkerEnter,
            onWorkerExit = onWorkerExit,
        )
    }

    internal fun runPipelined(
        blocks: List<ReaderBlock>,
        startIdx: Int,
        allowedSpokenIds: Set<Int>,
        engine: HolosTtsEngine,
        stressifier: UkrainianStressifier,
        voicePlan: AdaptiveVoicePlan,
        roleEngines: AdaptiveEngineSet,
        customDir: File?,
        speed: Float,
        supertonicEnglishPronunciation: Boolean,
        supertonicSteps: Int,
        flashSr: FlashSrOnnx?,
        flashSrPipeline: PipelinedFlashSrStream,
        outputSampleRate: Int,
        bookLanguage: String?,
        liveEmotion: LiveEmotionPacing?,
        abLoopBounds: () -> Pair<Int, Int>,
        clearAbLoop: () -> Unit,
        isCurrent: () -> Boolean,
        cancelled: AtomicBoolean,
        counters: GenerationCounters,
        elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onBlockBegin: (Int) -> Unit = {},
        onEmotionDecision: (blockIndex: Int, emotionId: Int?, unavailable: Boolean, effectiveSpeed: Float, pauseMs: Int) -> Unit = { _, _, _, _, _ -> },
        onBlockFailed: (Int, Throwable) -> Unit = { _, _ -> },
        onSubmittedBlockEnd: (blockIndex: Int, speechFrames: Long) -> Unit = { _, _ -> },
        offerPacket: (PlaybackPacket) -> Unit,
        onNoSpeechProduced: () -> Unit,
    ): Long {
        val defaultVoice = roleEngines.route(VoiceRole.NARRATOR).voice
        var i = startIdx
        var submittedAnySpeech = false
        var loopIterationsWithoutSpeech = 0

        while (i < blocks.size && isCurrent()) {
            val block = blocks[i]
            if (block.isSpeakable && i in allowedSpokenIds) {
                val blockSynthStartMs = elapsedRealtimeMs()
                onBlockBegin(i)
                val pacing = liveEmotion?.readyEmotion(block.text)
                val effectiveSpeed = HolosSafeSynthesizer.paceSpeed(speed, pacing)
                val pauseMs = pacing?.pauseMs ?: HolosSafeSynthesizer.INTER_SENTENCE_PAUSE_MS
                if (liveEmotion != null) {
                    onEmotionDecision(i, pacing?.id, liveEmotion.isUnavailable(), effectiveSpeed, pauseMs)
                    scheduleEmotionPrefetch(
                        liveEmotion = liveEmotion,
                        blocks = blocks,
                        currentIndex = i,
                        allowedSpokenIds = allowedSpokenIds,
                        hasHolos = roleEngines.hasHolos,
                        hasProducedAudio = submittedAnySpeech || counters.producedFrames.get() > 0L,
                        abLoopBounds = abLoopBounds,
                    )
                }
                var speechFrames = 0L
                flashSrPipeline.beginBlock(i, blockSynthStartMs)
                try {
                    if (voicePlan.enabled) {
                        val segments = AdaptiveVoiceRouter.segmentParagraphWithSpans(block.text, block.langSpans)
                        for ((segIdx, seg) in segments.withIndex()) {
                            if (!isCurrent()) return counters.producedFrames.get()
                            val route = roleEngines.route(seg.role)
                            val useFlash = route.engine is HolosTtsEngine.Holos
                            HolosSafeSynthesizer.synthesizeParagraphPipelined(
                                engine = route.engine,
                                stressifier = stressifier,
                                rawParagraph = seg.text,
                                voice = route.voice,
                                speed = speed,
                                cancelled = cancelled,
                                customVoicesDir = customDir,
                                supertonicEnglishPronunciation = supertonicEnglishPronunciation,
                                supertonicSteps = supertonicSteps,
                                flashSr = if (useFlash) flashSr else null,
                                readyEmotion = pacing,
                                flashSrPipeline = if (useFlash) flashSrPipeline else null,
                                onPipelinedOutputFrames = { speechFrames += it },
                                blockLang = block.lang,
                                inlineLangSpans = seg.langSpans,
                                bookLang = bookLanguage,
                            ) { chunk ->
                                val output = roleEngines.toOutput(chunk, route, false, outputSampleRate)
                                speechFrames += output.size.toLong()
                                flashSrPipeline.passthrough(output)
                            }
                            if (segIdx < segments.lastIndex && isCurrent()) {
                                val rolePause = FloatArray((outputSampleRate * ROLE_SWITCH_PAUSE_MS) / 1000)
                                speechFrames += rolePause.size.toLong()
                                flashSrPipeline.passthrough(rolePause)
                            }
                        }
                    } else {
                        HolosSafeSynthesizer.synthesizeParagraphPipelined(
                            engine = engine,
                            stressifier = stressifier,
                            rawParagraph = block.text,
                            voice = defaultVoice,
                            speed = speed,
                            cancelled = cancelled,
                            customVoicesDir = customDir,
                            supertonicEnglishPronunciation = supertonicEnglishPronunciation,
                            supertonicSteps = supertonicSteps,
                            flashSr = flashSr,
                            readyEmotion = pacing,
                            flashSrPipeline = flashSrPipeline,
                            onPipelinedOutputFrames = { speechFrames += it },
                            blockLang = block.lang,
                            inlineLangSpans = block.langSpans,
                            bookLang = bookLanguage,
                        ) { chunk ->
                            speechFrames += chunk.size.toLong()
                            flashSrPipeline.passthrough(chunk)
                        }
                    }
                } catch (blockErr: Throwable) {
                    if (!isCurrent()) return counters.producedFrames.get()
                    if (flashSrPipeline.hasFailed()) throw blockErr
                    onBlockFailed(i, blockErr)
                }

                if (isCurrent() && speechFrames > 0L) {
                    submittedAnySpeech = true
                    loopIterationsWithoutSpeech = 0
                    flashSrPipeline.markBlockEnd(i, blockSynthStartMs)
                }
                onSubmittedBlockEnd(i, speechFrames)
            }

            i = nextBlockIndex(
                current = i,
                blocks = blocks,
                allowedSpokenIds = allowedSpokenIds,
                loopIterationsWithoutSpeech = loopIterationsWithoutSpeech,
                abLoopBounds = abLoopBounds,
                clearAbLoop = clearAbLoop,
                onLoopAdvance = { loopIterationsWithoutSpeech = it },
            )
        }

        if (isCurrent()) {
            flashSrPipeline.finish()
            if (counters.producedFrames.get() > 0L) {
                offerPacket(PlaybackPacket.ChapterEnd)
            } else {
                onNoSpeechProduced()
            }
        }
        return counters.producedFrames.get()
    }

    fun run(
        blocks: List<ReaderBlock>,
        startIdx: Int,
        allowedSpokenIds: Set<Int>,
        engine: HolosTtsEngine,
        stressifier: UkrainianStressifier,
        voicePlan: AdaptiveVoicePlan,
        roleEngines: AdaptiveEngineSet,
        customDir: File?,
        speed: Float,
        supertonicEnglishPronunciation: Boolean,
        supertonicSteps: Int,
        flashSr: FlashSrOnnx?,
        outputSampleRate: Int,
        bookLanguage: String?,
        liveEmotion: LiveEmotionPacing?,
        abLoopBounds: () -> Pair<Int, Int>,
        clearAbLoop: () -> Unit,
        isCurrent: () -> Boolean,
        cancelled: AtomicBoolean,
        counters: GenerationCounters,
        onProducedDelta: (Long) -> Unit = {},
        onBlockBegin: (Int) -> Unit = {},
        onEmotionDecision: (blockIndex: Int, emotionId: Int?, unavailable: Boolean, effectiveSpeed: Float, pauseMs: Int) -> Unit = { _, _, _, _, _ -> },
        onBlockFailed: (Int, Throwable) -> Unit = { _, _ -> },
        onBlockComplete: (BlockSummary) -> Unit = {},
        offerPacket: (PlaybackPacket) -> Unit,
        onNoSpeechProduced: () -> Unit,
    ): Long {
        val defaultVoice = roleEngines.route(VoiceRole.NARRATOR).voice
        var i = startIdx
        var totalProducedFrames = 0L
        var loopIterationsWithoutSpeech = 0

        while (i < blocks.size && isCurrent()) {
            val block = blocks[i]
            if (i in allowedSpokenIds) {
                onBlockBegin(i)
                val pacing = liveEmotion?.readyEmotion(block.text)
                val effectiveSpeed = HolosSafeSynthesizer.paceSpeed(speed, pacing)
                val pauseMs = pacing?.pauseMs ?: HolosSafeSynthesizer.INTER_SENTENCE_PAUSE_MS
                if (liveEmotion != null) {
                    onEmotionDecision(i, pacing?.id, liveEmotion.isUnavailable(), effectiveSpeed, pauseMs)
                    scheduleEmotionPrefetch(
                        liveEmotion = liveEmotion,
                        blocks = blocks,
                        currentIndex = i,
                        allowedSpokenIds = allowedSpokenIds,
                        hasHolos = roleEngines.hasHolos,
                        hasProducedAudio = totalProducedFrames > 0L,
                        abLoopBounds = abLoopBounds,
                    )
                }

                var speechFrames = 0L
                fun emitPcm(samples: FloatArray) {
                    if (!isCurrent() || samples.isEmpty()) return
                    speechFrames += samples.size.toLong()
                    counters.producedFrames.addAndGet(samples.size.toLong())
                    onProducedDelta(samples.size.toLong())
                    offerPacket(PlaybackPacket.Audio(i, samples))
                }

                try {
                    if (voicePlan.enabled) {
                        val segments = AdaptiveVoiceRouter.segmentParagraphWithSpans(block.text, block.langSpans)
                        for ((segIdx, seg) in segments.withIndex()) {
                            if (!isCurrent()) return totalProducedFrames
                            val route = roleEngines.route(seg.role)
                            HolosSafeSynthesizer.synthesizeParagraphStreaming(
                                engine = route.engine,
                                stressifier = stressifier,
                                rawParagraph = seg.text,
                                voice = route.voice,
                                speed = speed,
                                cancelled = cancelled,
                                customVoicesDir = customDir,
                                supertonicEnglishPronunciation = supertonicEnglishPronunciation,
                                supertonicSteps = supertonicSteps,
                                flashSr = flashSr,
                                readyEmotion = pacing,
                                streamLiveFlashSr = true,
                                blockLang = block.lang,
                                inlineLangSpans = seg.langSpans,
                                bookLang = bookLanguage,
                            ) { chunk ->
                                val output = roleEngines.toOutput(chunk, route, flashSr != null, outputSampleRate)
                                emitPcm(output)
                            }
                            if (segIdx < segments.lastIndex && isCurrent()) {
                                val rolePause = FloatArray((outputSampleRate * ROLE_SWITCH_PAUSE_MS) / 1000)
                                emitPcm(rolePause)
                            }
                        }
                    } else {
                        HolosSafeSynthesizer.synthesizeParagraphStreaming(
                            engine = engine,
                            stressifier = stressifier,
                            rawParagraph = block.text,
                            voice = defaultVoice,
                            speed = speed,
                            cancelled = cancelled,
                            customVoicesDir = customDir,
                            supertonicEnglishPronunciation = supertonicEnglishPronunciation,
                            supertonicSteps = supertonicSteps,
                            flashSr = flashSr,
                            readyEmotion = pacing,
                            streamLiveFlashSr = true,
                            blockLang = block.lang,
                            inlineLangSpans = block.langSpans,
                            bookLang = bookLanguage,
                        ) { chunk ->
                            emitPcm(chunk)
                        }
                    }
                } catch (blockErr: Throwable) {
                    if (!isCurrent()) return totalProducedFrames
                    onBlockFailed(i, blockErr)
                }

                if (isCurrent() && speechFrames > 0L) {
                    totalProducedFrames += speechFrames
                    loopIterationsWithoutSpeech = 0
                    val paraPause = FloatArray((outputSampleRate * PARAGRAPH_PAUSE_MS) / 1000)
                    counters.producedFrames.addAndGet(paraPause.size.toLong())
                    onProducedDelta(paraPause.size.toLong())
                    offerPacket(PlaybackPacket.Audio(i, paraPause))
                    offerPacket(PlaybackPacket.BlockEnd(i, speechFrames))
                    onBlockComplete(
                        BlockSummary(
                            blockIndex = i,
                            speechFrames = speechFrames,
                            pauseFrames = paraPause.size.toLong(),
                            emotionId = pacing?.id,
                            effectiveSpeed = effectiveSpeed,
                            pauseMs = pauseMs,
                        )
                    )
                }
            }

            // True A-B loop check
            i = nextBlockIndex(
                current = i,
                blocks = blocks,
                allowedSpokenIds = allowedSpokenIds,
                loopIterationsWithoutSpeech = loopIterationsWithoutSpeech,
                abLoopBounds = abLoopBounds,
                clearAbLoop = clearAbLoop,
                onLoopAdvance = { loopIterationsWithoutSpeech = it },
            )
        }

        if (isCurrent()) {
            if (totalProducedFrames > 0L) {
                offerPacket(PlaybackPacket.ChapterEnd)
            } else {
                onNoSpeechProduced()
            }
        }
        return totalProducedFrames
    }
}

/**
 * Self-contained PCM consumer state machine mirroring [TtsPlaybackController]'s AudioTrack consumer
 * for deterministic G06 verification of low-water behavior, pause/resume/recovery PCM integrity,
 * monotonic progress, and generation fencing.
 */
internal class PcmConsumerEngine(
    private val sink: PcmAudioSink,
    private val sampleRate: Int,
    private val prebufferMs: Int,
    private val recoverFromStarvation: Boolean,
    private val queue: BlockingQueue<PlaybackPacket>,
    private val gen: Long,
    private val activeGen: AtomicLong,
    private val sessionCancel: AtomicBoolean,
    private val pausedFlag: AtomicBoolean,
    private val pauseLock: ReentrantLock,
    private val pauseChanged: java.util.concurrent.locks.Condition,
    private val counters: GenerationCounters,
    private val pollTimeoutMs: Long = 20L,
    private val waitForDrainPoll: (Long) -> Unit = { Thread.sleep(it) },
    private val onBufferingChanged: (Long, Boolean) -> Unit = { _, _ -> },
    private val onQueueEmptySample: (softwareQueuedFrames: Long, audioTrackRemainingFrames: Long, playbackStarted: Boolean, triggeredRefill: Boolean) -> Unit = { _, _, _, _ -> },
    private val trackOwner: TrackOwnershipCoordinator<PcmAudioSink>? = null,
    private val beforeTrackPublish: (() -> Unit)? = null,
    private val syncWorkerFactory: ((() -> Boolean) -> Thread)? = null,
    private val onOutputFailure: (() -> Unit)? = null,
    private val onBlockMarker: (blockIndex: Int, startFrame: Long) -> Unit = { _, _ -> },
    private val onLiveBlockMarker: ((blockIndex: Int, startFrame: Long, liveTiming: LiveBlockTimingHolder?) -> Unit)? = null,
) {
    private val trackLock: Any = trackOwner?.lock ?: Any()
    private val framePosition = AudioTrackFramePosition()
    private val prebuffer = PlaybackPrefill<PlaybackPacket>(sampleRate, prebufferMs)

    @Volatile var totalFramesWritten: Long = 0L
        private set
    @Volatile var refillPauseCount: Int = 0
        private set
    @Volatile var transientEmptyQueueCount: Int = 0
        private set
    @Volatile var drainResult = AudioDrainResult.STOPPED
        private set
    @Volatile var outputWriteFailed: Boolean = false
        private set
    @Volatile var trackWaitingForPcm: Boolean = false
        private set

    private var trackHasPlayed = false
    private var playbackStarted = false
    private var recovering = false
    private var lastEnqueuedBlock = -1
    private var lastEnqueuedLiveTiming: LiveBlockTimingHolder? = null

    private fun isCurrent(): Boolean = !sessionCancel.get() && activeGen.get() == gen

    fun readPlaybackPosition(): Long = synchronized(trackLock) {
        val played = framePosition.update(sink.playbackHeadPosition)
        if (played >= 0L && isCurrent()) {
            counters.playedFrames.set(played)
        }
        played
    }

    fun remainingAudioTrackFrames(): Long {
        val played = readPlaybackPosition()
        return audioTrackQueuedFramesEstimate(totalFramesWritten, played.toInt())
    }

    private fun awaitUnpaused(): Boolean {
        while (pausedFlag.get() && isCurrent()) {
            pauseLock.withLock {
                if (pausedFlag.get() && isCurrent()) {
                    try {
                        pauseChanged.await(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
            }
        }
        return isCurrent()
    }

    private fun ownsTrackLocked(): Boolean = trackOwner == null || trackOwner.currentTrack === sink

    private fun ensureTrackStarted(): Boolean = synchronized(trackLock) {
        if (!ownsTrackLocked() || !isCurrent() || pausedFlag.get() || trackWaitingForPcm) return@synchronized false
        if (sink.playState != AudioTrack.PLAYSTATE_PLAYING) {
            trackHasPlayed = true
            sink.play()
        }
        ownsTrackLocked() && isCurrent() && sink.playState == AudioTrack.PLAYSTATE_PLAYING
    }

    private fun holdTrackForRefill(): Boolean = synchronized(trackLock) {
        if (pausedFlag.get() || !isCurrent() || sink.playState != AudioTrack.PLAYSTATE_PLAYING) {
            return@synchronized false
        }
        val played = readPlaybackPosition()
        if (!prebuffer.trackDrained(totalFramesWritten, played)) return@synchronized false
        sink.pause()
        trackWaitingForPcm = true
        true
    }

    private fun recordOutputWriteFailure() {
        if (isCurrent()) {
            drainResult = AudioDrainResult.OUTPUT_ERROR
            outputWriteFailed = true
            sessionCancel.set(true)
            queue.clear()
            onOutputFailure?.invoke()
        }
    }

    private fun writeAudioPacket(ap: PlaybackPacket.Audio): Boolean {
        if (!isCurrent()) return false
        val isNewOccurrence = ap.liveTiming != null && ap.liveTiming !== lastEnqueuedLiveTiming
        if (ap.blockIndex != lastEnqueuedBlock || isNewOccurrence) {
            lastEnqueuedBlock = ap.blockIndex
            lastEnqueuedLiveTiming = ap.liveTiming
            onBlockMarker(ap.blockIndex, totalFramesWritten)
            onLiveBlockMarker?.invoke(ap.blockIndex, totalFramesWritten, ap.liveTiming)
        }
        var offset = 0
        val total = ap.samples.size
        while (offset < total && isCurrent()) {
            if (!awaitUnpaused()) return false
            if (!isCurrent()) return false
            if (!ensureTrackStarted()) continue
            val w = try {
                sink.write(ap.samples, offset, total - offset)
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
                recordOutputWriteFailure()
                return false
            }
            if (w < 0) {
                recordOutputWriteFailure()
                return false
            }
            if (w == 0) {
                Thread.sleep(5)
            } else {
                offset += w
                totalFramesWritten += w.toLong()
            }
        }
        return isCurrent()
    }

    private fun flushPrebuffer(): Boolean {
        if (prebuffer.packets.isEmpty() && !recovering) return true
        if (!awaitUnpaused()) return false
        synchronized(trackLock) {
            trackWaitingForPcm = false
        }
        for (packet in prebuffer.packets) {
            if (!isCurrent()) return false
            when (packet) {
                is PlaybackPacket.Audio -> if (!writeAudioPacket(packet)) return false
                is PlaybackPacket.BlockEnd -> {
                    lastEnqueuedBlock = -1
                    lastEnqueuedLiveTiming = null
                }
                PlaybackPacket.ChapterEnd -> Unit
            }
        }
        prebuffer.clear()
        playbackStarted = true
        if (recovering) {
            onBufferingChanged(gen, false)
        }
        recovering = false
        return true
    }

    fun runLoop() {
        beforeTrackPublish?.invoke()
        val owner = trackOwner
        if (owner != null) {
            val published = owner.publishTrack(isCurrent = { isCurrent() }, track = sink) {
                trackHasPlayed = false
                trackWaitingForPcm = false
            }
            if (!published) {
                try { sink.release() } catch (_: Exception) {}
                return
            }
        }
        val syncRunning = AtomicBoolean(true)
        var startedSync: Thread? = null
        if (owner != null && syncWorkerFactory != null) {
            val worker = syncWorkerFactory.invoke { syncRunning.get() && isCurrent() }
            if (owner.publishSyncWorker(isCurrent = { isCurrent() }, track = sink, worker = worker)) {
                startedSync = worker
                worker.start()
            }
        }
        val blockSpeechFrames = ConcurrentHashMap<Int, Long>()
        try {
            while (isCurrent()) {
                while (pausedFlag.get() && isCurrent()) {
                    if (!awaitUnpaused()) break
                }
                if (!isCurrent()) break

                val packet = queue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                if (packet == null) {
                    val remaining = remainingAudioTrackFrames()
                    val triggeredRefill = if (recoverFromStarvation && playbackStarted && holdTrackForRefill()) {
                        recovering = true
                        playbackStarted = false
                        refillPauseCount++
                        onBufferingChanged(gen, true)
                        true
                    } else {
                        if (playbackStarted && remaining > 0L) {
                            transientEmptyQueueCount++
                        }
                        false
                    }
                    onQueueEmptySample(0L, remaining, playbackStarted || triggeredRefill, triggeredRefill)
                    continue
                }

                when (packet) {
                    is PlaybackPacket.Audio -> {
                        if (!playbackStarted) {
                            prebuffer.add(packet, packet.samples.size)
                            if (prebuffer.ready && !flushPrebuffer()) break
                        } else {
                            if (!writeAudioPacket(packet)) break
                        }
                    }
                    is PlaybackPacket.BlockEnd -> {
                        blockSpeechFrames[packet.blockIndex] = packet.speechFrames
                        if (!consumeBufferedBlockEnd(
                                packet = packet,
                                recovering = recovering,
                                playbackStarted = playbackStarted,
                                prebuffer = prebuffer,
                                flushPrebuffer = { flushPrebuffer() },
                                resetLastEnqueuedBlock = {
                                    lastEnqueuedBlock = -1
                                    lastEnqueuedLiveTiming = null
                                },
                            )
                        ) break
                    }
                    is PlaybackPacket.ChapterEnd -> {
                        if (!playbackStarted && !flushPrebuffer()) break
                        drainResult = drainAudioTrack(
                            totalFramesWritten, sampleRate,
                            awaitPlayback = { awaitUnpaused() },
                            readPosition = { readPlaybackPosition() },
                            waitForPoll = waitForDrainPoll,
                        )
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Cancelled cleanly.
        } finally {
            if (drainResult == AudioDrainResult.OUTPUT_ERROR) {
                sessionCancel.set(true)
                queue.clear()
                onOutputFailure?.invoke()
            }
            syncRunning.set(false)
            startedSync?.let { worker ->
                worker.interrupt()
                try { worker.join(120) } catch (_: Exception) {}
            }
            synchronized(trackLock) {
                if (trackHasPlayed && (!isCurrent() || drainResult != AudioDrainResult.DRAINED)) {
                    try {
                        sink.pause()
                        sink.flush()
                    } catch (_: Exception) {}
                }
            }
            if (owner != null) {
                owner.releaseOwnership(sink, startedSync)
                try {
                    sink.stop()
                    sink.release()
                } catch (_: Exception) {}
            }
        }
    }
}
