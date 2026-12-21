package com.holos.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.holos.reader.epub.ReaderBlock
import com.holos.reader.g2p.UserStressOverrides
import com.holos.reader.remote.EffectiveLiveTransport
import com.holos.reader.remote.LiveAudioFormat
import com.holos.reader.remote.LiveFormatDecision
import com.holos.reader.remote.LiveTransportPolicy
import com.holos.reader.remote.NetworkCost
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderOpusNegotiator
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.PreparedStressPart
import com.holos.reader.remote.ReaderApiV1
import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.ReaderFlashSrProfile
import com.holos.reader.remote.READER_FLASH_SR_RATE
import com.holos.reader.remote.needsFlashSrChoice
import com.holos.reader.remote.ReaderChapterCache
import com.holos.reader.remote.ReaderSingleVoiceProfile
import com.holos.reader.remote.ReaderContextualStressProfile
import com.holos.reader.remote.ReaderContextualStressSession
import com.holos.reader.remote.contextualPronunciationRevision
import com.holos.reader.remote.ReaderEmotionBlock
import com.holos.reader.remote.ReaderEmotionCache
import com.holos.reader.remote.ReaderEmotionClient
import com.holos.reader.remote.ReaderEmotionProfile
import com.holos.reader.remote.ReaderNarrationControl
import com.holos.reader.remote.EMOTION_LAB_RATE
import com.holos.reader.remote.emotionSpeedMilli
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.ReaderServerSettings
import com.holos.reader.remote.effectiveNarrationControlsCapability
import com.holos.reader.remote.needsExplicitSingleVoice
import com.holos.reader.remote.requirePreparedText
import com.holos.reader.ui.AppStrings
import com.holos.reader.ui.BionicTextHelper
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Look-ahead Producer–Consumer TTS playback controller for EPUB 3 chapters (v5.1):
 *
 * - Stores `applicationContext` only (zero Activity context leaks).
 * - Per-session [AtomicBoolean] cancellation token eliminates zombie synthesis across rapid seeks.
 * - Non-blocking [stop] never stalls the UI thread.
 * - Synchronized `trackLock` + full [AudioTrack.write] partial/error handling.
 * - Supports real pre-rendered offline chapter WAV playback (zero ONNX CPU usage) with `.idx` sync.
 * - Supports true A–B block loop ([setAbLoop] / [clearAbLoop]).
 */
class TtsPlaybackController(context: Context) : AutoCloseable, ReaderPlaybackController {

    interface Listener {
        fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String)
        fun onActiveBlockChanged(blockIndex: Int)
        fun onActiveWordChanged(blockIndex: Int, wordStart: Int, wordEnd: Int) {}
        fun onChapterFinished(stopForSleepTimer: Boolean = false)
        fun onSleepTimerChanged() {}
        fun onError(message: String)
        fun onPreparedBlockNarrationConflict(message: String) = onError(message)
        /** Pause lasted long enough that the current paragraph should be spoken again. */
        fun onLongResumeRewind(generation: Long) {}
        /** Generation-scoped AudioTrack refill buffering state (#172). */
        fun onAudioBufferingChanged(generation: Long, isBuffering: Boolean) {}
        /** Effective remote streaming codec/profile for the active playback operation (#152). */
        fun onEffectiveTransportChanged(transport: EffectiveLiveTransport?) {}
        /** Explicit consent required before PCM16 fallback under forced Data Saver on a metered network (#152). */
        fun onMeteredPcmFallbackConsentRequired(blockIndex: Int, voiceName: String, sampleRate: Int) {}
    }

    data class OfflineBlockIndex(
        val blockIndex: Int,
        val startSample: Long,
        val speechSamples: Long,
    )

    // Packet type shared with LiveProducerLoop and PcmConsumerEngine.

    private data class BlockMarker(
        val blockIndex: Int,
        val startFrame: Long,
        val text: String,
        val liveTiming: LiveBlockTimingHolder? = null,
    )

    private val appContext: Context = context.applicationContext
    private val trackOwner = TrackOwnershipCoordinator<AudioTrack>()
    private val trackLock: Any get() = trackOwner.lock

    @Volatile
    private var activeCancel: AtomicBoolean? = null
    @Volatile private var activeRemote: ReaderRequestCancellation? = null
    @Volatile private var activeFlashSrPipeline: PipelinedFlashSrStream? = null
    private val pausedFlag = AtomicBoolean(false)
    private val pauseLock = ReentrantLock()
    private val pauseChanged = pauseLock.newCondition()
    private val listeningPrefs = ReaderPreferences(appContext)
    @Volatile private var pausedAtElapsedMs = 0L
    // Gain and the first-play flag are protected by trackLock.
    private var trackHasPlayed = false
    private var trackWaitingForPcm = false
    private var edgeFrom = 1f
    private var edgeTo = 1f
    private var edgeGain = 1f
    private var edgeStartedAt = 0L
    private var lastAppliedGain = -1f
    private val playingFlag = AtomicBoolean(false)
    private val sleepTracker = SleepDeadlineTracker()
    val sleepTimerPreset: Int get() = sleepTracker.selectedPreset
    private val activeBlock = AtomicInteger(-1)
    private val confirmedAudibleBlock = AtomicInteger(-1)
    private val queuedNextBlockAtomic = AtomicInteger(-1)
    private val sessionGen = AtomicLong(0L)
    private data class ExplicitLocalSource(val generation: Long, val chapter: Pair<String, Int>, val wav: File)
    private data class PendingPausedSeek(
        val blocks: List<ReaderBlock>,
        val startBlockIndex: Int,
        val offlineWavFile: File?,
        val remoteCacheBook: Pair<String, Int>?,
        val bookLanguage: String?,
        val allowMeteredPcmFallbackOnce: Boolean,
        val offlineOnly: Boolean,
    )
    @Volatile private var explicitLocalSource: ExplicitLocalSource? = null
    @Volatile private var pendingPausedSeek: PendingPausedSeek? = null

    internal fun explicitLocalWavForChapter(bookId: String?, chapterIndex: Int): File? {
        val source = explicitLocalSource ?: return null
        return source.wav.takeIf {
            source.chapter.first == bookId && source.chapter.second == chapterIndex &&
                playingFlag.get() && source.generation == sessionGen.get()
        }
    }

    val isPinnedOfflinePlayback: Boolean
        get() {
            val source = explicitLocalSource ?: return false
            return playingFlag.get() && source.generation == sessionGen.get()
        }

    fun effectiveMediaSessionSpeed(preferredSpeed: Float): Float =
        resolveEffectivePlaybackSpeed(isPinnedOfflinePlayback, preferredSpeed)

    @Volatile private var diagnosticSystemSession = 0L
    @Volatile private var activeCounters = GenerationCounters()
    private val producedSamplesAtomic = AtomicLong(0L)
    private val playedSamplesAtomic = AtomicLong(0L)
    @Volatile private var sessionStartMs: Long = 0L
    @Volatile private var perfModeTag: String = "LIVE"
    @Volatile private var perfEmotionOn: Boolean = false
    @Volatile private var perfFlashSrOn: Boolean = false
    @Volatile private var activeTimingSourceValue: TimingSource = TimingSource.BLOCK_ONLY
    @Volatile private var activeOfflineCacheNameValue: String? = null
    @Volatile private var activeOfflineGenerationValue: String? = null
    @Volatile private var activeOfflineSampleRateValue: Int = 0

    // True A-B loop bounds (inclusive block indices; -1 = disabled)
    @Volatile
    var abLoopStart: Int = -1
        private set
    @Volatile
    var abLoopEnd: Int = -1
        private set

    @Volatile
    var listener: Listener? = null

    @Volatile
    private var initThread: Thread? = null
    @Volatile
    private var producerThread: Thread? = null
    @Volatile
    private var consumerThread: Thread? = null
    private val currentTrack: AudioTrack? get() = trackOwner.currentTrack

    override val isPlaying: Boolean get() = playingFlag.get()
    override val isPaused: Boolean get() = pausedFlag.get()
    val currentBlockIndex: Int get() = activeBlock.get()
    internal val consumedFrames: Long get() = activeCounters.playedFrames.get()
    internal val producedFrames: Long get() = activeCounters.producedFrames.get()
    internal val queuedNextBlockIndex: Int get() = queuedNextBlockAtomic.get()
    internal val activeTimingSource: TimingSource get() = activeTimingSourceValue
    internal val activeOfflineCacheName: String? get() = activeOfflineCacheNameValue
    internal val activeOfflineGeneration: String? get() = activeOfflineGenerationValue
    internal val activeOfflineSampleRate: Int get() = activeOfflineSampleRateValue

    fun setAbLoop(startBlock: Int, endBlock: Int) {
        if (startBlock >= 0 && endBlock >= startBlock) {
            abLoopStart = startBlock
            abLoopEnd = endBlock
        } else {
            clearAbLoop()
        }
    }

    fun clearAbLoop() {
        abLoopStart = -1
        abLoopEnd = -1
    }

    private val sleepScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "HolosSleepDeadline").apply { isDaemon = true }
    }
    @Volatile
    private var sleepFuture: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile
    internal var lastEffectiveTransport: EffectiveLiveTransport? = null
    internal val focusGate = PlaybackFocusGate()
    override val currentSessionGeneration: Long get() = sessionGen.get()

    override fun onAudioFocusGranted(generation: Long) {
        focusGate.onFocusGranted(generation)
    }

    override fun onAudioFocusDenied(generation: Long) {
        if (focusGate.onFocusDenied(generation) && sessionGen.get() == generation) {
            activeCancel?.set(true)
            activeRemote?.disconnect()
            playingFlag.set(false)
            pausedFlag.set(false)
            signalPauseWaiters()
            listener?.onPlaybackStateChanged(
                false,
                false,
                AppStrings.t(appContext, "Не вдалося отримати аудіофокус", "Audio focus denied"),
            )
        }
    }

    private fun cancelScheduledSleep() {
        sleepFuture?.cancel(false)
        sleepFuture = null
    }

    private fun scheduleSleepDeadline(gen: Long, sessionCancel: AtomicBoolean?) {
        cancelScheduledSleep()
        if (!sleepTracker.hasActiveDeadline()) return
        val delayMs = sleepTracker.remainingMs()
        sleepFuture = sleepScheduler.schedule({
            if (sessionGen.get() == gen) {
                if (sessionCancel != null && !sessionCancel.get() && playingFlag.get()) {
                    handleSleepExpiry(sessionCancel)
                } else {
                    // A timer armed while idle still expires, without stopping the next session.
                    consumeSleepDeadline()
                }
            }
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    @Volatile private var externalSleepDeadlineElapsedMs: Long = 0L

    fun setExternalSleepFadeDeadlineMs(deadlineElapsedMs: Long) {
        externalSleepDeadlineElapsedMs = deadlineElapsedMs.coerceAtLeast(0L)
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepTracker.setMinutes(minutes)
        scheduleSleepDeadline(sessionGen.get(), activeCancel)
        listener?.onSleepTimerChanged()
    }

    fun setSleepAtChapterEnd(enabled: Boolean) {
        sleepTracker.setChapterEnd(enabled)
        cancelScheduledSleep()
        listener?.onSleepTimerChanged()
    }

    private fun consumeSleepDeadline(): Boolean {
        if (!sleepTracker.consumeIfExpired()) return false
        listener?.onSleepTimerChanged()
        return true
    }

    private fun finishChapter(gen: Long, sessionCancel: AtomicBoolean, stopForSleep: Boolean) {
        if (!isCurrent(gen, sessionCancel)) return
        if (stopForSleep) {
            listener?.onSleepTimerChanged()
            listener?.onPlaybackStateChanged(
                false,
                false,
                AppStrings.t(appContext, "Зупинено наприкінці розділу", "Stopped at end of chapter"),
            )
        }
        Handler(Looper.getMainLooper()).post {
            if (isCurrent(gen, sessionCancel)) {
                explicitLocalSource = null
                listener?.onChapterFinished(stopForSleepTimer = stopForSleep)
            }
        }
    }

    private fun handleSleepExpiry(sessionCancel: AtomicBoolean): Boolean {
        if (sessionCancel !== activeCancel || !consumeSleepDeadline()) return false
        sessionCancel.set(true)
        if (activeCancel === sessionCancel) activeRemote?.disconnect()
        playingFlag.set(false)
        pausedFlag.set(false)
        signalPauseWaiters()
        synchronized(trackLock) {
            try {
                currentTrack?.pause()
                currentTrack?.flush()
            } catch (_: Exception) {}
        }
        listener?.onPlaybackStateChanged(false, false, AppStrings.t(appContext, "Таймер сну завершено", "Sleep timer finished"))
        return true
    }

    fun startFrom(
        blocks: List<ReaderBlock>,
        startBlockIndex: Int,
        offlineWavFile: File? = null,
        requireFocusGrant: Boolean = false,
        remoteCacheBook: Pair<String, Int>? = null,
        bookLanguage: String? = null,
        allowMeteredPcmFallbackOnce: Boolean = false,
        offlineOnly: Boolean = false,
        expectedContentDigest: String? = null,
    ): Long {
        // A configured-source request replaces the explicit choice even if preflight rejects it.
        val replacedExplicitSource = !offlineOnly && explicitLocalSource != null
        if (replacedExplicitSource) stop()
        if (!offlineOnly) {
            val startingSettings = ReaderServerSettings(appContext)
            val startingEndpoint = startingSettings.forNarration()
            if (startingSettings.hasPreparedBlockNarrationConflict(startingEndpoint)) {
                if (!replacedExplicitSource) stop()
                listener?.onPreparedBlockNarrationConflict(preparedBlockNarrationConflictMessage())
                return 0L
            }
            if (remoteCacheBook == null || startingSettings.privateCacheSelection(startingEndpoint) == null) {
                if (startingSettings.needsContextualStressChoice(startingEndpoint)) {
                    listener?.onError(contextualStressRemoteNotAvailable())
                    return 0L
                }
                if (startingSettings.needsFlashSrChoice(startingEndpoint)) {
                    listener?.onError(flashRemoteNotAvailable())
                    return 0L
                }
                if (startingEndpoint != null && startingSettings.emotionWasRequested(startingEndpoint) &&
                    startingSettings.emotionFor(startingEndpoint) == null) {
                    listener?.onError(emotionRemoteNotAvailable())
                    return 0L
                }
                if (startingSettings.needsExplicitSingleVoice(startingEndpoint)) {
                    listener?.onError(adaptiveRemoteNotAvailable())
                    return 0L
                }
                if (startingSettings.needsNarrationControlsChoice(startingEndpoint)) {
                    listener?.onError(narrationControlsRemoteNotAvailable())
                    return 0L
                }
            }
        }
        pendingPausedSeek = null
        internalPreviewAudio.bookPlaybackRequested()
        if (!replacedExplicitSource) stop()
        if (blocks.isEmpty()) return 0L
        if (consumeSleepDeadline()) {
            listener?.onPlaybackStateChanged(false, false, AppStrings.t(appContext, "Таймер сну завершено", "Sleep timer finished"))
            return 0L
        }

        val gen = sessionGen.incrementAndGet()
        if (offlineOnly && offlineWavFile != null && remoteCacheBook != null) {
            explicitLocalSource = ExplicitLocalSource(gen, remoteCacheBook, offlineWavFile)
        }
        val genCounters = GenerationCounters()
        activeCounters = genCounters
        val sessionCancel = AtomicBoolean(false)
        activeCancel = sessionCancel
        val remoteCancellation = ReaderRequestCancellation { !isCurrent(gen, sessionCancel) }
        activeRemote = remoteCancellation
        focusGate.beginSession(gen, requireFocusGrant)
        pausedFlag.set(false)
        playingFlag.set(true)
        scheduleSleepDeadline(gen, sessionCancel)

        sessionStartMs = SystemClock.elapsedRealtime()
        producedSamplesAtomic.set(0L)
        playedSamplesAtomic.set(0L)
        queuedNextBlockAtomic.set(-1)
        val diagnosticSession = if (TtsDiagnostics.ENABLED) TtsDiagnostics.now() else 0L
        val diagnosticTraceId = if (TtsDiagnostics.ENABLED) TtsDiagnostics.newTraceId() else ""
        if (TtsDiagnostics.ENABLED) diagnosticSystemSession = diagnosticSession
        val startIdx = startBlockIndex.coerceIn(0, blocks.lastIndex)
        listener?.onPlaybackStateChanged(
            isPlaying = true,
            isPaused = false,
            statusText = AppStrings.t(appContext, "Підготовка голосу…", "Preparing voice…"),
        )

        val bootstrap = Thread({
            if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
            if (!isCurrent(gen, sessionCancel) || handleSleepExpiry(sessionCancel)) {
                return@Thread
            }
            if (TtsDiagnostics.ENABLED) {
                TtsDiagnostics.startSystemSampler(appContext, diagnosticSession) {
                    isCurrent(gen, sessionCancel) && playingFlag.get()
                }
            }
            val prefs = ReaderPreferences(appContext)
            val speed = prefs.speechSpeed

            val startDecision = ExplicitStartEligibility.resolve(blocks, startIdx)
            val spokenIds = startDecision.baseSpokenIds
            if (startDecision.route == ExplicitStartEligibility.Route.NOTHING_TO_READ) {
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    listener?.onPlaybackStateChanged(false, false, AppStrings.t(appContext, "Немає тексту для озвучення", "No text to read"))
                }
                return@Thread
            }
            if (offlineOnly) {
                var validatedOfflineMissingExplicitNote = false
                if (offlineWavFile != null) {
                    val readLease = OfflineStorageManager.acquireRead(offlineWavFile)
                    if (readLease != null) {
                        var handedOff = false
                        try {
                            val validated = OfflineAudioCache.validate(offlineWavFile, spokenIds, expectedContentDigest)
                            val cachedIndices = validated?.entries?.mapTo(HashSet()) { it.blockIndex } ?: emptySet()
                            if (validated != null && ExplicitStartEligibility.canUseCachedWav(startDecision, startIdx, cachedIndices)) {
                                startOfflineWavPipeline(gen, genCounters, sessionCancel, blocks, startIdx, speed, validated, readLease, diagnosticSession, diagnosticTraceId)
                                handedOff = true
                                return@Thread
                            } else if (validated != null && startDecision.isExplicitExcludedNote) {
                                validatedOfflineMissingExplicitNote = true
                            }
                        } finally {
                            if (!handedOff) readLease.close()
                        }
                    }
                }
                failOfflinePlayback(
                    gen, sessionCancel,
                    if (validatedOfflineMissingExplicitNote) {
                        AppStrings.t(
                            appContext,
                            "Ця виноска відсутня у збереженому офлайн-аудіо.",
                            "This footnote is not included in the saved offline audio.",
                        )
                    } else {
                        AppStrings.t(
                            appContext,
                            "Збережене аудіо недоступне або пошкоджене. Завантажте розділ знову.",
                            "Saved audio is unavailable or corrupted. Please download the chapter again.",
                        )
                    },
                )
                return@Thread
            }
            val remoteSettings = ReaderServerSettings(appContext)
            val remote = remoteSettings.forNarration()
            val flashBlocked = remoteSettings.needsFlashSrChoice(remote)
            val emotion = remote?.let(remoteSettings::emotionFor)
            val emotionBlocked = remote != null && remoteSettings.emotionWasRequested(remote) && emotion == null
            val contextualStressBlocked = remoteSettings.needsContextualStressChoice(remote)
            val requestedControl = remote?.let(remoteSettings::requestedNarrationControl)
            val preparedConflict = emotion?.paragraphPacing == false && requestedControl != null
            val remoteNarrationControl = if (preparedConflict) null else remote?.let(remoteSettings::narrationControlFor)
            val narrationControlsBlocked = requestedControl != null && remoteNarrationControl != requestedControl
            val blocked = contextualStressBlocked || emotionBlocked || flashBlocked ||
                narrationControlsBlocked || remoteSettings.needsExplicitSingleVoice(remote)
            val privateCache = if (blocked && !preparedConflict && remoteCacheBook != null) {
                remoteSettings.privateCacheSelection(remote)
            } else null
            val blockedMessage = {
                when {
                    privateCache != null -> AppStrings.t(appContext,
                        "Власний голос або його рецепт недоступний. Виберіть голос у налаштуваннях озвучки.",
                        "The private voice or its recipe is unavailable. Choose a voice in narration settings.")
                    contextualStressBlocked -> contextualStressRemoteNotAvailable()
                    emotionBlocked -> emotionRemoteNotAvailable()
                    flashBlocked -> flashRemoteNotAvailable()
                    narrationControlsBlocked -> narrationControlsRemoteNotAvailable()
                    else -> adaptiveRemoteNotAvailable()
                }
            }
            if (blocked && privateCache == null) {
                if (isCurrent(gen, sessionCancel)) {
                    stop()
                    if (preparedConflict) listener?.onPreparedBlockNarrationConflict(preparedBlockNarrationConflictMessage())
                    else listener?.onError(blockedMessage())
                }
                return@Thread
            }
            val contextualStress = remote?.let(remoteSettings::contextualStressFor)
            val adaptivePlan = remote?.let(remoteSettings::remoteVoicePlan)
            val remoteFlashSr = remote?.let(remoteSettings::flashSrFor)
            val pronunciations = if (remote == null) null else try {
                HolosEngineHolder.getRemotePronunciations(appContext)
            } catch (_: Exception) {
                if (isCurrent(gen, sessionCancel)) {
                    stop()
                    listener?.onError(AppStrings.t(appContext, "Не вдалося прочитати словник наголосів.", "Could not read the pronunciation dictionary."))
                }
                return@Thread
            }
            val primary = if (emotion != null) remoteSettings.overview()?.voice?.name else null
            val singleVoiceProfile = if (remote != null && privateCache == null && adaptivePlan == null && remoteFlashSr == null) {
                remoteSettings.verifiedSingleVoiceProfile(remote)
            } else null
            val remoteFile = if (remote != null && remoteCacheBook != null && (!narrationControlsBlocked || privateCache != null)) {
                resolveRemoteOfflineChapterFile(
                    offlineDir = offlineDir(appContext),
                    bookId = remoteCacheBook.first,
                    chapterIndex = remoteCacheBook.second,
                    origin = remote.origin,
                    speed = speed,
                    blocks = blocks,
                    adaptivePlan = privateCache?.plan ?: adaptivePlan,
                    flashSr = privateCache?.flash ?: remoteFlashSr,
                    emotion = privateCache?.emotion ?: emotion,
                    contextualStress = privateCache?.stress ?: contextualStress,
                    primaryVoice = primary,
                    pronunciationRevision = pronunciations?.revision,
                    legacyAdaptiveFingerprint = if (privateCache == null) remoteSettings.legacyAdaptiveFingerprint(remote) else null,
                    narrationControl = if (privateCache != null) privateCache.narrationControl else remoteNarrationControl,
                    singleVoiceProfile = singleVoiceProfile,
                    legacyFlashSrCacheKey = if (privateCache == null) remoteSettings.legacyFlashSrCacheKey(remote) else null,
                )
            } else null
            for (cachedFile in if (remote != null) listOfNotNull(remoteFile) else listOfNotNull(offlineWavFile)) {
                val readLease = OfflineStorageManager.acquireRead(cachedFile)
                if (readLease != null) {
                    var handedOff = false
                    try {
                        val localDigest = if (remote == null) expectedContentDigest else null
                        val validated = OfflineAudioCache.validate(cachedFile, spokenIds, localDigest)
                        val cachedIndices = validated?.entries?.mapTo(HashSet()) { it.blockIndex } ?: emptySet()
                        if (validated != null && ExplicitStartEligibility.canUseCachedWav(startDecision, startIdx, cachedIndices)) {
                            startOfflineWavPipeline(gen, genCounters, sessionCancel, blocks, startIdx, speed, validated, readLease, diagnosticSession, diagnosticTraceId)
                            handedOff = true
                            return@Thread
                        }
                    } finally {
                        if (!handedOff) readLease.close()
                    }
                }
            }

            if (blocked) {
                if (isCurrent(gen, sessionCancel)) {
                    stop()
                    listener?.onError(blockedMessage())
                }
                return@Thread
            }

            if (remote != null) {
                startRemotePipeline(
                    remote, remoteSettings, remoteCancellation, gen, genCounters, sessionCancel, blocks, startIdx, speed, diagnosticSession, diagnosticTraceId, adaptivePlan, remoteFlashSr,
                    checkNotNull(pronunciations), emotion, remoteCacheBook?.second, primary, contextualStress,
                    allowMeteredPcmFallbackOnce = allowMeteredPcmFallbackOnce,
                    narrationControl = remoteNarrationControl,
                )
                return@Thread
            }

            // Live ONNX streaming pipeline
            val engineLease = try {
                traceTts(TtsTraceStage.ENGINE_ACQUIRE) { HolosEngineHolder.acquireEngineLease(appContext) }
            } catch (t: Throwable) {
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    listener?.onError(
                        AppStrings.t(appContext, "Помилка завантаження моделі: ", "Model load error: ") +
                            (t.message ?: t.javaClass.simpleName)
                    )
                }
                return@Thread
            }
            if (!isCurrent(gen, sessionCancel)) {
                engineLease?.close()
                return@Thread
            }
            val engine = engineLease?.engine
            if (engine == null) {
                playingFlag.set(false)
                listener?.onError(
                    AppStrings.t(
                        appContext,
                        "Спочатку завантажте модель HolosTTS (~320 МБ) на головному екрані.",
                        "Please download the HolosTTS model (~320 MB) on the library screen first.",
                    )
                )
                return@Thread
            }

            val stressifier = try {
                traceTts(TtsTraceStage.STRESS_INIT) { HolosEngineHolder.getStressifier(appContext) }
            } catch (t: Throwable) {
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    listener?.onError(
                        AppStrings.t(appContext, "Помилка ініціалізації наголосів: ", "Stress init error: ") +
                            (t.message ?: t.javaClass.simpleName)
                    )
                }
                engineLease.close()
                return@Thread
            }
            if (!isCurrent(gen, sessionCancel)) {
                engineLease.close()
                return@Thread
            }

            val voicePlan = AdaptiveVoicePlan.capture(appContext, prefs)
            val roleEngines = try {
                traceTts(TtsTraceStage.ADAPTIVE_ACQUIRE) { AdaptiveEngineSet.acquire(appContext, engine, voicePlan) }
            } catch (t: Throwable) {
                engineLease.close()
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    listener?.onError(t.message ?: t.javaClass.simpleName)
                }
                return@Thread
            }
            if (!isCurrent(gen, sessionCancel)) {
                roleEngines.close()
                engineLease.close()
                return@Thread
            }
            val customDir = HolosEngineHolder.getCustomVoicesDir(appContext)
            val flashSrLease = if (roleEngines.hasHolos) {
                traceTts(TtsTraceStage.FLASHSR_ACQUIRE) { HolosEngineHolder.acquireFlashSrLease(appContext) }
            } else null
            val flashSr = flashSrLease?.engine
            val outputSampleRate = roleEngines.outputRate(flashSr != null)
            val liveEmotion = if (prefs.emotionPacingEnabled) {
                LiveEmotionPacing(
                    executor = emotionWorker,
                    cancelled = { !isCurrent(gen, sessionCancel) },
                    diagnosticSession = diagnosticSession,
                    isWarm = { HolosEngineHolder.isEmotionSessionWarm(appContext) },
                    canStartColdInit = { genCounters.playableReserveMs(outputSampleRate) >= MIN_EMOTION_COLD_INIT_RESERVE_MS },
                ) { text ->
                    try {
                        val lease = traceTts(TtsTraceStage.EMOTION_ACQUIRE) { HolosEngineHolder.acquireEmotionLease(appContext) }
                        lease?.use {
                            if (isCurrent(gen, sessionCancel)) {
                                traceTts(TtsTraceStage.EMOTION_CLASSIFY) { it.engine.classify(text) }
                            } else null
                        }
                    } catch (error: Exception) {
                        Log.w(TAG, "Live emotion inference failed", error)
                        null
                    }
                }
            } else null
            val queue = LinkedBlockingQueue<PlaybackPacket>(48)
            val blockSpeechFrames = ConcurrentHashMap<Int, Long>()
            val holosInputRate = (engine as? HolosTtsEngine.Holos)?.sampleRate
                ?: VoiceRole.entries.firstNotNullOfOrNull { (roleEngines.route(it).engine as? HolosTtsEngine.Holos)?.sampleRate }
                ?: 24_000
            val flashSrPipeline = if (flashSr != null) {
                LiveProducerLoop.createPipelinedStream(
                    inputRate = holosInputRate,
                    outputSampleRate = outputSampleRate,
                    isCurrent = { isCurrent(gen, sessionCancel) },
                    enhanceWithDry = { samples, dry ->
                        traceTts(TtsTraceStage.FLASHSR) {
                            flashSr.enhanceTo48k(samples, holosInputRate, { !isCurrent(gen, sessionCancel) }, dryReference = dry)
                        }
                    },
                    counters = genCounters,
                    onProducedDelta = { delta ->
                        if (isCurrent(gen, sessionCancel)) {
                            producedSamplesAtomic.addAndGet(delta)
                        }
                    },
                    offerPacket = { packet -> offerBlocking(queue, packet, gen, sessionCancel) },
                    onWorkerBlockComplete = { blockIdx, workerBlockSpeechFrames, startedAtMs ->
                        blockSpeechFrames[blockIdx] = workerBlockSpeechFrames
                        val synthMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
                        val audioMs = (workerBlockSpeechFrames * 1000L) / outputSampleRate.coerceAtLeast(1)
                        if (audioMs > 0L) {
                            val rtf = synthMs.toDouble() / audioMs.toDouble()
                            Log.i(
                                PERF_TAG,
                                String.format(
                                    java.util.Locale.US,
                                    "synth block=%d synthMs=%d audioMs=%d rtf=%.2f screenOn=%b emotion=%b flashSr=%b ep=%s",
                                    blockIdx, synthMs, audioMs, rtf, isScreenInteractive(), perfEmotionOn, perfFlashSrOn, HolosEngineHolder.activeAccelerator,
                                ),
                            )
                        }
                    },
                    onWorkerEnter = {
                        if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession)
                    },
                    onWorkerExit = {
                        if (TtsDiagnostics.ENABLED) TtsDiagnostics.leave()
                        flashSrLease.close()
                    },
                )
            } else null
            val releaseAllLeases = {
                liveEmotion?.close()
                if (flashSrPipeline != null) {
                    if (activeFlashSrPipeline === flashSrPipeline) activeFlashSrPipeline = null
                    flashSrPipeline.close()
                } else {
                    flashSrLease?.close()
                }
                roleEngines.close()
                engineLease.close()
            }

            val hasSpeakable = (startIdx until blocks.size).any { blocks[it].isSpeakable }
            if (!hasSpeakable) {
                releaseAllLeases()
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    finishChapter(gen, sessionCancel, sleepTracker.consumeChapterEnd())
                }
                return@Thread
            }
            if (isCurrent(gen, sessionCancel)) {
                activeFlashSrPipeline = flashSrPipeline
            }

            listener?.onPlaybackStateChanged(
                isPlaying = true,
                isPaused = false,
                statusText = AppStrings.t(appContext, "Синтез…", "Synthesizing…"),
            )

            // Producer: pre-synthesizes current + upcoming paragraphs ahead of playback (with A-B loop & per-block isolation)
            perfModeTag = "LIVE"
            perfEmotionOn = liveEmotion != null
            perfFlashSrOn = flashSr != null
            if (TtsDiagnostics.ENABLED) {
                val flags = (if (flashSr != null) 1L else 0L) or
                    (if (liveEmotion != null) 2L else 0L) or
                    (if (prefs.contextualStressEnabled) 4L else 0L) or
                    (if (voicePlan.enabled) 8L else 0L)
                TtsDiagnostics.event(TtsTraceStage.RUN_CONFIG, a = 1L, b = flags, c = outputSampleRate.toLong())
                val provider = when {
                    HolosEngineHolder.activeAccelerator.startsWith("NNAPI") -> 1L
                    HolosEngineHolder.activeAccelerator.startsWith("XNNPACK") -> 2L
                    HolosEngineHolder.activeAccelerator.startsWith("CPU") -> 3L
                    else -> 0L
                }
                TtsDiagnostics.event(TtsTraceStage.ENGINE_CONFIG, a = engine.modelId.ordinal.toLong(), b = provider, c = prefs.cpuThreads.toLong())
            }
            val prod = Thread({
                if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
                try {
                    val allowedSpokenIds = NarrationPlan.spokenBlockIds(blocks).toHashSet().apply {
                        if (blocks.getOrNull(startIdx)?.type == com.holos.reader.epub.BlockType.FOOTNOTE) {
                            add(startIdx)
                        }
                    }
                    if (flashSrPipeline != null) {
                        LiveProducerLoop.runPipelined(
                            blocks = blocks,
                            startIdx = startIdx,
                            allowedSpokenIds = allowedSpokenIds,
                            engine = engine,
                            stressifier = stressifier,
                            voicePlan = voicePlan,
                            roleEngines = roleEngines,
                            customDir = customDir,
                            speed = speed,
                            supertonicEnglishPronunciation = prefs.supertonicEnglishPronunciation,
                            supertonicSteps = prefs.supertonicSteps,
                            flashSr = flashSr,
                            flashSrPipeline = flashSrPipeline,
                            outputSampleRate = outputSampleRate,
                            bookLanguage = bookLanguage,
                            liveEmotion = liveEmotion,
                            abLoopBounds = { abLoopStart to abLoopEnd },
                            clearAbLoop = ::clearAbLoop,
                            isCurrent = { isCurrent(gen, sessionCancel) },
                            cancelled = sessionCancel,
                            counters = genCounters,
                            elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
                            onBlockBegin = { blockIdx ->
                                if (TtsDiagnostics.ENABLED) TtsDiagnostics.beginBlock(blockIdx)
                            },
                            onEmotionDecision = { blockIdx, emotionId, unavailable, effectiveSpeed, pauseMs ->
                                if (TtsDiagnostics.ENABLED) {
                                    val decision = emotionId?.toLong() ?: if (unavailable) -2L else -1L
                                    TtsDiagnostics.event(
                                        TtsTraceStage.EMOTION_PACING,
                                        blockIdx,
                                        a = decision,
                                        b = (effectiveSpeed * 1000).toLong(),
                                        c = pauseMs.toLong(),
                                    )
                                }
                            },
                            onBlockFailed = { blockIdx, blockErr ->
                                Log.w(TAG, "Skipping failed block #$blockIdx: ${blockErr.message}", blockErr)
                            },
                            onSubmittedBlockEnd = { _, speechFrames ->
                                if (TtsDiagnostics.ENABLED) TtsDiagnostics.endBlock(speechFrames, outputSampleRate)
                            },
                            offerPacket = { packet -> offerBlocking(queue, packet, gen, sessionCancel) },
                            onNoSpeechProduced = {
                                sessionCancel.set(true)
                                listener?.onError(
                                    AppStrings.t(appContext, "Не вдалося синтезувати жодного абзацу розділу", "Failed to synthesize any paragraph in this chapter")
                                )
                            },
                        )
                    } else {
                        var blockSynthStartMs = 0L
                        LiveProducerLoop.run(
                            blocks = blocks,
                            startIdx = startIdx,
                            allowedSpokenIds = allowedSpokenIds,
                            engine = engine,
                            stressifier = stressifier,
                            voicePlan = voicePlan,
                            roleEngines = roleEngines,
                            customDir = customDir,
                            speed = speed,
                            supertonicEnglishPronunciation = prefs.supertonicEnglishPronunciation,
                            supertonicSteps = prefs.supertonicSteps,
                            flashSr = null,
                            outputSampleRate = outputSampleRate,
                            bookLanguage = bookLanguage,
                            liveEmotion = liveEmotion,
                            abLoopBounds = { abLoopStart to abLoopEnd },
                            clearAbLoop = ::clearAbLoop,
                            isCurrent = { isCurrent(gen, sessionCancel) },
                            cancelled = sessionCancel,
                            counters = genCounters,
                            onProducedDelta = { delta ->
                                if (isCurrent(gen, sessionCancel)) {
                                    producedSamplesAtomic.addAndGet(delta)
                                }
                            },
                            onBlockBegin = { blockIdx ->
                                blockSynthStartMs = SystemClock.elapsedRealtime()
                                if (TtsDiagnostics.ENABLED) TtsDiagnostics.beginBlock(blockIdx)
                            },
                            onEmotionDecision = { blockIdx, emotionId, unavailable, effectiveSpeed, pauseMs ->
                                if (TtsDiagnostics.ENABLED) {
                                    val decision = emotionId?.toLong() ?: if (unavailable) -2L else -1L
                                    TtsDiagnostics.event(
                                        TtsTraceStage.EMOTION_PACING,
                                        blockIdx,
                                        a = decision,
                                        b = (effectiveSpeed * 1000).toLong(),
                                        c = pauseMs.toLong(),
                                    )
                                }
                            },
                            onBlockFailed = { blockIdx, blockErr ->
                                Log.w(TAG, "Skipping failed block #$blockIdx: ${blockErr.message}", blockErr)
                            },
                            onBlockComplete = { summary ->
                                blockSpeechFrames[summary.blockIndex] = summary.speechFrames
                                val synthMs = (SystemClock.elapsedRealtime() - blockSynthStartMs).coerceAtLeast(1L)
                                val audioMs = (summary.speechFrames * 1000L) / outputSampleRate.coerceAtLeast(1)
                                if (audioMs > 0L) {
                                    val rtf = synthMs.toDouble() / audioMs.toDouble()
                                    Log.i(
                                        PERF_TAG,
                                        String.format(
                                            java.util.Locale.US,
                                            "synth block=%d synthMs=%d audioMs=%d rtf=%.2f screenOn=%b emotion=%b flashSr=%b ep=%s",
                                            summary.blockIndex, synthMs, audioMs, rtf, isScreenInteractive(), perfEmotionOn, perfFlashSrOn, HolosEngineHolder.activeAccelerator,
                                        ),
                                    )
                                }
                                if (TtsDiagnostics.ENABLED) TtsDiagnostics.endBlock(summary.speechFrames, outputSampleRate)
                            },
                            offerPacket = { packet -> offerBlocking(queue, packet, gen, sessionCancel) },
                            onNoSpeechProduced = {
                                sessionCancel.set(true)
                                listener?.onError(
                                    AppStrings.t(appContext, "Не вдалося синтезувати жодного абзацу розділу", "Failed to synthesize any paragraph in this chapter")
                                )
                            },
                        )
                    }
                } catch (t: Throwable) {
                    if (isCurrent(gen, sessionCancel)) {
                        sessionCancel.set(true)
                        listener?.onError(
                            AppStrings.t(appContext, "Помилка синтезу: ", "Synthesis error: ") +
                                (t.message ?: t.javaClass.simpleName)
                        )
                    }
                } finally {
                    releaseAllLeases()
                }
            }, "HolosProducer")

            launchConsumer(
                gen = gen,
                genCounters = genCounters,
                sessionCancel = sessionCancel,
                diagnosticSession = diagnosticSession,
                diagnosticTraceId = diagnosticTraceId,
                blocks = blocks,
                sampleRate = outputSampleRate,
                speed = speed,
                queue = queue,
                blockSpeechFrames = blockSpeechFrames,
                producer = prod,
                prebufferMs = 1200,
                recoverFromStarvation = true,
                playingLabel = AppStrings.t(appContext, "Озвучення…", "Playing…"),
                onProducerNotStarted = { releaseAllLeases() },
            )
        }, "HolosBootstrap")

        initThread = bootstrap
        bootstrap.start()
        return gen
    }

    private fun adaptiveRemoteNotAvailable() = AppStrings.t(
        appContext,
        "Для адаптивного озвучення оберіть локальні голоси або явно оберіть один голос сервера.",
        "For adaptive narration, choose on-device voices or explicitly choose one server voice.",
    )

    private fun flashRemoteNotAvailable() = AppStrings.t(appContext,
        "Серверний FlashSR змінився. Перевірте сервер або явно вимкніть FlashSR.",
        "Server FlashSR changed. Test the server again or explicitly turn off FlashSR.")

    private fun emotionRemoteNotAvailable() = AppStrings.t(
        appContext,
        "Серверний ритм емоцій недоступний. Перевірте сервер або явно вимкніть цей режим.",
        "Server Emotion Pacing is unavailable. Test the server again or explicitly turn it off.",
    )

    private fun contextualStressRemoteNotAvailable() = AppStrings.t(
        appContext,
        "Серверні контекстні наголоси недоступні. Перевірте сервер або вимкніть цей режим.",
        "Server Contextual Stress is unavailable. Test the connection or turn it off in settings.",
    )

    private fun preparedBlockNarrationConflictMessage() = AppStrings.t(
        appContext,
        "Параметри дикції несумісні з поблочним режимом «Динамічні емоції». Вимкніть один із них у налаштуваннях озвучення.",
        "Narration controls cannot be used with prepared-block Dynamic Emotions. Turn off either option in Audio Settings.",
    )

    private fun narrationControlsRemoteNotAvailable() = AppStrings.t(
        appContext,
        "Сервер не підтримує вибрані параметри дикції. Перевірте сервер або скиньте їх у налаштуваннях.",
        "Server narration controls are unavailable. Test the server again or reset them in Settings.",
    )

    private fun startRemotePipeline(
        endpoint: ReaderServerSettings.Endpoint,
        settings: ReaderServerSettings,
        request: ReaderRequestCancellation,
        gen: Long,
        genCounters: GenerationCounters,
        sessionCancel: AtomicBoolean,
        blocks: List<ReaderBlock>,
        startIdx: Int,
        speed: Float,
        diagnosticSession: Long,
        diagnosticTraceId: String,
        adaptivePlan: ReaderAdaptivePlan?,
        flashSr: ReaderFlashSrProfile?,
        pronunciations: UserStressOverrides.Snapshot,
        emotion: ReaderEmotionProfile?,
        chapter: Int?,
        primary: String?,
        contextualStress: ReaderContextualStressProfile?,
        allowMeteredPcmFallbackOnce: Boolean = false,
        narrationControl: ReaderNarrationControl? = null,
    ) {
        confirmedAudibleBlock.set(-1)
        val activeStreamBlockIndex = AtomicInteger(startIdx)
        var effectiveVoiceLabel = adaptivePlan?.voiceIds?.firstOrNull()
            ?: settings.overview()?.voice?.name
            ?: "server"
        var effectiveSampleRate = if (flashSr != null) READER_FLASH_SR_RATE
            else adaptivePlan?.liveRate ?: settings.overview()?.voice?.sampleRate ?: 24000
        fun consentStillCurrent(): Boolean {
            val currentPlan = settings.remoteVoicePlan(endpoint)
            val planMatches = if (adaptivePlan == null) currentPlan == null else adaptivePlan.matchesLivePlaybackSelection(currentPlan)
            return settings.isAllowed(endpoint) && planMatches &&
                settings.flashSrFor(endpoint) == flashSr && !settings.needsFlashSrChoice(endpoint) &&
                settings.emotionFor(endpoint) == emotion && settings.emotionWasRequested(endpoint) == (emotion != null) &&
                settings.contextualStressMatches(endpoint, contextualStress) &&
                settings.narrationControlMatches(endpoint, narrationControl) &&
                (emotion == null || settings.overview()?.voice?.name == primary)
        }

        fun fail(error: Exception) {
            if (!isCurrent(gen, sessionCancel) || !sessionCancel.compareAndSet(false, true)) return
            request.disconnect()
            signalPauseWaiters()
            Handler(Looper.getMainLooper()).post {
                if (sessionGen.get() != gen) return@post
                playingFlag.set(false)
                pausedFlag.set(false)
                lastEffectiveTransport = null
                listener?.onEffectiveTransportChanged(null)
                val e = error as? ReaderApiException
                if (e?.problem == ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED) {
                    listener?.onPlaybackStateChanged(
                        false,
                        false,
                        AppStrings.t(appContext, "Потрібна згода на PCM", "PCM consent required"),
                    )
                    val resumeBlock = resolveMeteredPcmConsentResumeBlock(
                        startBlock = startIdx,
                        confirmedAudibleBlock = confirmedAudibleBlock.get(),
                    )
                    listener?.onMeteredPcmFallbackConsentRequired(
                        resumeBlock,
                        effectiveVoiceLabel,
                        effectiveSampleRate,
                    )
                    return@post
                }
                val detail = formatRemotePlayErrorDetail(
                    error = e,
                    emotionActive = emotion != null,
                    contextualStressUnavailable = ::contextualStressRemoteNotAvailable,
                    narrationControlsUnavailable = ::narrationControlsRemoteNotAvailable,
                    tr = { uk, en -> AppStrings.t(appContext, uk, en) },
                )
                listener?.onError(AppStrings.t(appContext, "Віддалене озвучення перервано. ", "Remote narration interrupted. ") + detail)
            }
        }

        val api: ReaderApiV1
        val paced: ReaderEmotionClient?
        val capabilities = try {
            api = ReaderApiV1(endpoint.origin, endpoint.token, appContext, endpoint.confirmedPlainLan)
            paced = emotion?.takeUnless { it.paragraphPacing }?.let {
                check(flashSr == null && chapter != null && consentStillCurrent())
                ReaderEmotionClient(endpoint.origin, checkNotNull(endpoint.token), it)
            }
            (paced?.discoverOrdinary(request) ?: api.discover(request)).also {
                requirePreparedText(it.live)
                contextualStress?.verify(it)
                if (flashSr != null) flashSr.verify(it) else adaptivePlan?.verify(it, offline = false)
                if (emotion != null && (it.emotion != emotion || primary != it.live.voice ||
                    !emotion.acceptsSelection(adaptivePlan, it.live.voice))) {
                    throw ReaderApiException(ReaderApiProblem.RECIPE_CHANGED, errorCode = "emotion_recipe_changed")
                }
                if (narrationControl?.isActive == true) {
                    val controlCapability = if (paced != null) null else
                        effectiveNarrationControlsCapability(it, adaptivePlan, flashSr, includeOffline = false)
                    if (controlCapability == null || controlCapability.recipe != narrationControl.recipe ||
                        !controlCapability.supports(narrationControl)) {
                        throw ReaderApiException(ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE)
                    }
                }
            }
        } catch (error: Exception) {
            val apiErr = error as? ReaderApiException
            if (emotion != null && apiErr?.problem == ReaderApiProblem.RECIPE_CHANGED &&
                apiErr.errorCode == "emotion_recipe_changed" &&
                isCurrent(gen, sessionCancel) && consentStillCurrent()) settings.markEmotionChanged(endpoint, emotion)
            fail(error)
            return
        }
        if (!isCurrent(gen, sessionCancel)) return

        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val blockSpeechFrames = ConcurrentHashMap<Int, Long>()
        val occurrenceCounter = AtomicLong(0L)
        val activeProducerTiming = java.util.concurrent.atomic.AtomicReference<LiveBlockTimingHolder?>(null)
        val effectiveLivePlan = if (paced != null) adaptivePlan else resolveLiveAdaptivePlanForTransport(
            capabilities = capabilities,
            adaptivePlan = adaptivePlan,
            flashSr = flashSr,
            narrationControl = narrationControl,
            liveTransportPolicy = settings.liveTransportPolicy(),
            networkCost = api.networkCost(),
            deviceHasOpusDecoder = com.holos.reader.remote.OggOpusLiveDecoder.isOpusDecoderAvailable(),
            allowMeteredPcmFallback = allowMeteredPcmFallbackOnce,
        )
        val rate = if (paced != null) EMOTION_LAB_RATE else
            if (flashSr != null) READER_FLASH_SR_RATE else effectiveLivePlan?.liveRate ?: capabilities.live.sampleRate
        effectiveVoiceLabel = effectiveLivePlan?.voiceIds?.firstOrNull() ?: capabilities.live.voice
        effectiveSampleRate = rate
        perfModeTag = "REMOTE"
        perfEmotionOn = emotion != null
        perfFlashSrOn = flashSr != null
        val producer = Thread({
            if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
            try {
                // Do not send book text until this playback generation has audio focus.
                if (!focusGate.awaitGrant(gen, sessionCancel)) {
                    fail(IllegalStateException("Audio focus unavailable"))
                    return@Thread
                }
                val stressifier by lazy { HolosEngineHolder.getRemoteStressifier(appContext, pronunciations) }
                val contextualSession = contextualStress?.let { ReaderContextualStressSession(api, it) { stressifier } }
                RemoteLiveBlockRunner.run(
                    generation = gen,
                    isCurrent = { g -> isCurrent(g, sessionCancel) },
                    consentStillCurrent = ::consentStillCurrent,
                    cancel = request,
                    blocks = blocks,
                    startIdx = startIdx,
                    sampleRate = rate,
                    abLoopBounds = { abLoopStart to abLoopEnd },
                    streamBlock = block@{ blockIdx, block, feed, setPauseMs ->
                        activeStreamBlockIndex.set(blockIdx)
                        val occurrenceTiming = LiveBlockTimingHolder(
                            occurrenceId = occurrenceCounter.incrementAndGet(),
                            blockIndex = blockIdx,
                        )
                        activeProducerTiming.set(occurrenceTiming)
                        if (paced != null && emotion != null) {
                            if (!awaitUnpaused(gen, sessionCancel)) return@block false
                            // R348: Enforce Data Saver before preparing or streaming PCM-only emotionPreparedBlock Play.
                            var pcmTransport = resolveEmotionPcmLiveTransport(
                                policy = settings.liveTransportPolicy(),
                                networkCost = api.networkCost(),
                                allowMeteredPcmFallback = allowMeteredPcmFallbackOnce,
                            )
                            val resolve = contextualSession?.let { session ->
                                { parts: List<PreparedStressPart> ->
                                    session.resolveParts(block.index, parts, capabilities.maxTextCodePoints, request, ::consentStillCurrent)
                                }
                            }
                            val prepared = ReaderEmotionBlock.prepareReaderBlock(
                                checkNotNull(chapter), block.index, emotionSpeedMilli(speed), emotion, block.text,
                                adaptivePlan, capabilities.live.voice, stressifier, capabilities.maxTextCodePoints,
                                resolveStress = resolve,
                            )
                            var reportedTransport = false
                            paced.play(
                                block = prepared,
                                cancel = request,
                                mayContinue = ::consentStillCurrent,
                                mayDispatchRequest = {
                                    pcmTransport = resolveEmotionPcmLiveTransport(
                                        policy = settings.liveTransportPolicy(),
                                        networkCost = api.networkCost(),
                                        allowMeteredPcmFallback = allowMeteredPcmFallbackOnce,
                                    )
                                    true
                                },
                            ) { bytes ->
                                if (!reportedTransport && isCurrent(gen, sessionCancel)) {
                                    reportedTransport = true
                                    lastEffectiveTransport = pcmTransport
                                    listener?.onEffectiveTransportChanged(pcmTransport)
                                }
                                feed(FloatArray(bytes.size / 2) { frame ->
                                    ((bytes[2 * frame + 1].toInt() shl 8) or (bytes[2 * frame].toInt() and 0xff)) / 32768f
                                })
                            }
                            true
                        } else {
                            val contextualSegments = contextualSession?.let {
                                if (!awaitUnpaused(gen, sessionCancel)) return@block false
                                it.resolve(block.index, block.text, capabilities.maxTextCodePoints,
                                    flashSr?.combinedPlan ?: effectiveLivePlan, request, ::consentStillCurrent)
                            }
                            api.streamBlock(
                                capabilities, block.text, speed, request, stressify = { stressifier.stressify(it) },
                                awaitPlayback = { awaitUnpaused(gen, sessionCancel) },
                                maySendText = ::consentStillCurrent,
                                adaptivePlan = effectiveLivePlan.takeIf { flashSr == null },
                                flashSr = flashSr,
                                contextualSegments = contextualSegments,
                                emotionPacing = emotion?.takeIf { it.paragraphPacing },
                                onPacedPause = setPauseMs,
                                liveTransportPolicy = settings.liveTransportPolicy(),
                                liveTransportPolicyProvider = { settings.liveTransportPolicy() },
                                allowMeteredPcmFallback = allowMeteredPcmFallbackOnce,
                                onEffectiveTransport = { transport ->
                                    if (isCurrent(gen, sessionCancel)) {
                                        lastEffectiveTransport = transport
                                        listener?.onEffectiveTransportChanged(transport)
                                    }
                                },
                                onRoleSwitchPauseFrames = { frames -> feed(FloatArray(frames)) },
                                narrationControl = narrationControl,
                                traceId = diagnosticTraceId.ifEmpty { null },
                                onStreamTrace = if (TtsDiagnostics.ENABLED) { ev ->
                                    when (ev.stage) {
                                        com.holos.reader.remote.RemoteStreamTraceEvent.Stage.REQUEST_START ->
                                            TtsDiagnostics.event(
                                                TtsTraceStage.REMOTE_REQUEST,
                                                blockIdx,
                                                if (ev.useOpus) 1L else 0L,
                                                ev.sampleRate.toLong(),
                                            )
                                        com.holos.reader.remote.RemoteStreamTraceEvent.Stage.HEADERS_RECEIVED ->
                                            TtsDiagnostics.event(
                                                TtsTraceStage.REMOTE_HEADERS,
                                                blockIdx,
                                                ev.reqElapsedUs,
                                                ev.httpStatus.toLong(),
                                                ev.sampleRate.toLong(),
                                            )
                                        com.holos.reader.remote.RemoteStreamTraceEvent.Stage.FIRST_PCM_FRAME ->
                                            TtsDiagnostics.event(
                                                TtsTraceStage.REMOTE_FIRST_PCM,
                                                blockIdx,
                                                ev.reqElapsedUs,
                                                ev.firstPcmFrames.toLong(),
                                                ev.sampleRate.toLong(),
                                            )
                                    }
                                } else null,
                                onLiveBlockTiming = { track ->
                                    if (isCurrent(gen, sessionCancel)) {
                                        occurrenceTiming.track = track.copy(blockId = blockIdx)
                                    }
                                },
                                onPcm = feed,
                            )
                        }
                    },
                    onAudio = { blockIdx, samples ->
                        val holder = activeProducerTiming.get()?.takeIf { it.blockIndex == blockIdx }
                        if (isCurrent(gen, sessionCancel)) {
                            genCounters.producedFrames.addAndGet(samples.size.toLong())
                            producedSamplesAtomic.addAndGet(samples.size.toLong())
                        }
                        offerBlocking(queue, PlaybackPacket.Audio(blockIdx, samples, holder), gen, sessionCancel)
                    },
                    onBlockComplete = { blockIdx, speechFrames, pause ->
                        val holder = activeProducerTiming.get()?.takeIf { it.blockIndex == blockIdx }
                        if (isCurrent(gen, sessionCancel)) {
                            genCounters.producedFrames.addAndGet(pause.size.toLong())
                            producedSamplesAtomic.addAndGet(pause.size.toLong())
                        }
                        offerBlocking(queue, PlaybackPacket.Audio(blockIdx, pause, holder), gen, sessionCancel)
                        offerBlocking(queue, PlaybackPacket.BlockEnd(blockIdx, speechFrames), gen, sessionCancel)
                        activeProducerTiming.compareAndSet(holder, null)
                    },
                    onChapterEnd = { offerBlocking(queue, PlaybackPacket.ChapterEnd, gen, sessionCancel) },
                )
            } catch (error: Exception) {
                fail(error)
            } finally {
                activeProducerTiming.set(null)
                if (TtsDiagnostics.ENABLED) TtsDiagnostics.leave()
            }
        }, "ReaderRemoteProducer")

        launchConsumer(
            gen, genCounters, sessionCancel, diagnosticSession, diagnosticTraceId, blocks, rate, speed, queue, blockSpeechFrames, producer,
            prebufferMs = 1200,
            recoverFromStarvation = true,
            playingLabel = AppStrings.t(appContext, "Віддалене озвучення…", "Remote narration…"),
            onConsumerStopped = request::disconnect,
        )
    }

    /**
     * Streams a pre-rendered 16-bit PCM WAV chapter directly from disk without invoking ONNX!
     */
    private fun startOfflineWavPipeline(
        gen: Long,
        genCounters: GenerationCounters,
        sessionCancel: AtomicBoolean,
        blocks: List<ReaderBlock>,
        startIdx: Int,
        speed: Float,
        validated: OfflineAudioCache.ValidatedChapter,
        readLease: OfflineStorageManager.Lease,
        diagnosticSession: Long,
        diagnosticTraceId: String,
    ) {
        val wavFile = validated.wavFile
        val index = validated.entries
        val sampleRate = validated.sampleRate
        val expectedGeneration = OfflineTimingSidecar.extractRemoteGenerationFromFilename(validated.wavFile)
        val chapterTiming = OfflineTimingSidecar.loadForValidatedChapter(validated, blocks, expectedGeneration)
        if (!isCurrent(gen, sessionCancel)) {
            readLease.close()
            return
        }
        val initialTimingSource = when {
            chapterTiming == null -> TimingSource.ESTIMATED_FALLBACK
            chapterTiming.blocks.any { it.granularity == TimingGranularity.WORD && it.spans.isNotEmpty() } -> TimingSource.VALIDATED_WORD
            chapterTiming.blocks.any { it.granularity == TimingGranularity.SENTENCE && it.spans.isNotEmpty() } -> TimingSource.VALIDATED_SENTENCE
            else -> TimingSource.BLOCK_ONLY
        }
        activeOfflineCacheNameValue = wavFile.name
        activeOfflineGenerationValue = expectedGeneration
        activeOfflineSampleRateValue = sampleRate
        activeTimingSourceValue = initialTimingSource
        Log.i(
            "HolosTiming",
            "cache_lookup file=${wavFile.name} sampleRate=$sampleRate gen=${expectedGeneration ?: "local"} " +
                "sidecar=${chapterTiming != null} source=${initialTimingSource.wireName}",
        )
        val queue = LinkedBlockingQueue<PlaybackPacket>(48)
        val blockSpeechFrames = ConcurrentHashMap<Int, Long>()
        for (entry in index) {
            blockSpeechFrames[entry.blockIndex] = entry.speechSamples
        }
        val firstEntryIdx = index.indexOfFirst { it.blockIndex >= startIdx }.coerceAtLeast(0)

        listener?.onPlaybackStateChanged(
            isPlaying = true,
            isPaused = false,
            statusText = AppStrings.t(appContext, "Офлайн-аудіо…", "Offline audio…"),
        )

        perfModeTag = "WAV"
        perfEmotionOn = false
        perfFlashSrOn = false
        if (TtsDiagnostics.ENABLED) {
            TtsDiagnostics.event(TtsTraceStage.RUN_CONFIG, a = 2L, c = sampleRate.toLong())
        }
        val prod = Thread({
            if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
            try {
                RandomAccessFile(wavFile, "r").use { raf ->
                    val totalSamples = validated.totalSamples
                    if (raf.length() != 44L + totalSamples * 2L) {
                        throw java.io.EOFException("Offline WAV changed after validation")
                    }
                    val bufBytes = ByteArray(16384) // 8,192 16-bit samples per chunk (~340 ms)

                    var entryPos = firstEntryIdx
                    while (entryPos < index.size && isCurrent(gen, sessionCancel)) {
                        val entry = index[entryPos]
                        val nextStart = if (entryPos + 1 < index.size) index[entryPos + 1].startSample else totalSamples
                        val samplesToRead = (nextStart - entry.startSample).coerceAtLeast(0L)

                        raf.seek(44L + entry.startSample * 2L)
                        var remaining = samplesToRead
                        while (remaining > 0L && isCurrent(gen, sessionCancel)) {
                            val toReadSamples = minOf(remaining, (bufBytes.size / 2).toLong()).toInt()
                            val nBytes = raf.read(bufBytes, 0, toReadSamples * 2)
                            if (nBytes <= 0 || (nBytes and 1) != 0) {
                                throw java.io.EOFException("Premature EOF in offline WAV at block ${entry.blockIndex}")
                            }
                            val actualSamples = nBytes / 2
                            val floats = FloatArray(actualSamples)
                            var bi = 0
                            for (s in 0 until actualSamples) {
                                val lo = bufBytes[bi].toInt() and 0xFF
                                val hi = bufBytes[bi + 1].toInt()
                                val pcm16 = (hi shl 8) or lo
                                floats[s] = pcm16 / 32768f
                                bi += 2
                            }
                            if (isCurrent(gen, sessionCancel)) {
                                genCounters.producedFrames.addAndGet(actualSamples.toLong())
                                producedSamplesAtomic.addAndGet(actualSamples.toLong())
                            }
                            offerBlocking(queue, PlaybackPacket.Audio(entry.blockIndex, floats), gen, sessionCancel)
                            remaining -= actualSamples
                        }
                        if (isCurrent(gen, sessionCancel)) {
                            offerBlocking(queue, PlaybackPacket.BlockEnd(entry.blockIndex, entry.speechSamples), gen, sessionCancel)
                        }

                        // True A-B loop check for offline WAV, bounded strictly to entries in [loopA..loopB].
                        entryPos = OfflineWavAbLoopPlanner.nextEntryPos(
                            entryBlockIndices = index.map { it.blockIndex },
                            currentEntryPos = entryPos,
                            loopStartBlock = abLoopStart,
                            loopEndBlock = abLoopEnd,
                        )
                    }
                    if (isCurrent(gen, sessionCancel)) {
                        offerBlocking(queue, PlaybackPacket.ChapterEnd, gen, sessionCancel)
                    }
                }
            } catch (t: Throwable) {
                failOfflinePlayback(
                    gen, sessionCancel,
                    AppStrings.t(appContext, "Помилка офлайн-аудіо: ", "Offline audio error: ") +
                        (t.message ?: t.javaClass.simpleName),
                )
            } finally {
                readLease.close()
            }
        }, "HolosOfflineProducer")

        launchConsumer(
            gen = gen,
            genCounters = genCounters,
            sessionCancel = sessionCancel,
            diagnosticSession = diagnosticSession,
            diagnosticTraceId = diagnosticTraceId,
            blocks = blocks,
            sampleRate = sampleRate,
            speed = speed,
            queue = queue,
            blockSpeechFrames = blockSpeechFrames,
            producer = prod,
            prebufferMs = 200,
            playingLabel = AppStrings.t(appContext, "Офлайн-аудіо", "Offline audio"),
            chapterTiming = chapterTiming,
            onProducerNotStarted = readLease::close,
        )
    }

    private fun failOfflinePlayback(gen: Long, sessionCancel: AtomicBoolean, message: String) {
        if (!isCurrent(gen, sessionCancel)) return
        Handler(Looper.getMainLooper()).post {
            if (!isCurrent(gen, sessionCancel)) return@post
            stop()
            listener?.onError(message)
        }
    }

    private fun launchConsumer(
        gen: Long,
        genCounters: GenerationCounters,
        sessionCancel: AtomicBoolean,
        diagnosticSession: Long,
        diagnosticTraceId: String,
        blocks: List<ReaderBlock>,
        sampleRate: Int,
        speed: Float,
        queue: LinkedBlockingQueue<PlaybackPacket>,
        blockSpeechFrames: ConcurrentHashMap<Int, Long>,
        producer: Thread,
        prebufferMs: Int,
        recoverFromStarvation: Boolean = false,
        playingLabel: String,
        chapterTiming: ValidatedChapterTiming? = null,
        onProducerNotStarted: (() -> Unit)? = null,
        onConsumerStopped: (() -> Unit)? = null,
    ) {
        val cons = Thread({
            if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
            val trackInitStarted = if (TtsDiagnostics.ENABLED) TtsDiagnostics.now() else 0L
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .setBufferSizeInBytes(4 * sampleRate * 4)
                    .build().apply {
                        // PlaybackPrefill owns startup. A four-second platform threshold can silence a short final seek.
                        if (android.os.Build.VERSION.SDK_INT >= 31) setStartThresholdInFrames(1)
                    }
            } catch (t: Throwable) {
                if (isCurrent(gen, sessionCancel)) {
                    playingFlag.set(false)
                    sessionCancel.set(true)
                    listener?.onError(
                        AppStrings.t(appContext, "Помилка аудіовиходу: ", "Audio output error: ") +
                            (t.message ?: t.javaClass.simpleName)
                    )
                }
                onConsumerStopped?.invoke()
                return@Thread
            } finally {
                if (TtsDiagnostics.ENABLED) TtsDiagnostics.finish(TtsTraceStage.TRACK_INIT, trackInitStarted)
            }
            val published = trackOwner.publishTrack(
                isCurrent = { isCurrent(gen, sessionCancel) },
                track = track,
            ) {
                trackHasPlayed = false
                trackWaitingForPcm = false
                lastAppliedGain = -1f
                edgeGain = 1f
                edgeFrom = 1f
                edgeTo = 1f
            }
            if (!published) {
                try {
                    track.release()
                } catch (_: Exception) {
                }
                onConsumerStopped?.invoke()
                if (sessionGen.get() == gen) {
                    listener?.onAudioBufferingChanged(gen, false)
                    playingFlag.set(false)
                    pausedFlag.set(false)
                    queuedNextBlockAtomic.set(-1)
                    listener?.onPlaybackStateChanged(
                        false,
                        false,
                        AppStrings.t(appContext, "Зупинено", "Stopped"),
                    )
                }
                return@Thread
            }

            val pendingMarkers = ConcurrentLinkedQueue<BlockMarker>()
            val syncRunning = AtomicBoolean(true)
            var lastEnqueuedBlock = -1
            var lastEnqueuedLiveTiming: LiveBlockTimingHolder? = null
            var totalFramesWritten = 0L
            var drainResult = AudioDrainResult.STOPPED
            var outputWriteFailed = false
            var legacyUnderruns = 0
            var lastLoggedUnderruns = 0
            var firstWrite = true
            var lastTrackSample = 0L
            var emptySince = 0L
            val framePosition = AudioTrackFramePosition()

            fun readPlaybackPosition(): Long = synchronized(trackLock) {
                framePosition.update(track.playbackHeadPosition).also { played ->
                    if (played >= 0L && currentTrack === track && isCurrent(gen, sessionCancel)) {
                        genCounters.playedFrames.set(played)
                        playedSamplesAtomic.set(played)
                    }
                }
            }

            fun remainingAudioTrackFrames(): Long {
                val played = try { readPlaybackPosition() } catch (_: Exception) { return -1L }
                return audioTrackQueuedFramesEstimate(totalFramesWritten, played.toInt())
            }

            fun sampleTrack(blockIndex: Int, consumerPendingFrames: Int): Long {
                if (!TtsDiagnostics.ENABLED) return -1L
                val now = TtsDiagnostics.now()
                if (lastTrackSample != 0L && now - lastTrackSample < 250_000_000L) return -1L
                lastTrackSample = now
                val played = try { readPlaybackPosition() } catch (_: Exception) { null }
                val queued = played?.let { audioTrackQueuedFramesEstimate(totalFramesWritten, it.toInt()) } ?: -1L
                val packets = queue.toTypedArray()
                val queuedPcm = packets.sumOf { if (it is PlaybackPacket.Audio) it.samples.size.toLong() else 0L }
                TtsDiagnostics.trackSample(
                    blockIndex, sampleRate, totalFramesWritten, played ?: -1L,
                    queued, packets.size, queuedPcm, consumerPendingFrames,
                )
                val count = try { track.underrunCount } catch (_: Exception) { lastLoggedUnderruns }
                val delta = (count - lastLoggedUnderruns).coerceAtLeast(0)
                if (delta > 0) {
                    TtsDiagnostics.event(TtsTraceStage.TRACK_UNDERRUN, blockIndex, count.toLong(), delta.toLong(), queued)
                }
                lastLoggedUnderruns = count
                return queued
            }

            val sync = Thread({
                if (TtsDiagnostics.ENABLED) TtsDiagnostics.enter(diagnosticSession, traceId = diagnosticTraceId)
                var currentMarker: BlockMarker? = null
                var currentTimeline: List<BionicTextHelper.WordSpan> = emptyList()
                var lastWordStart = -1
                var lastWordEnd = -1
                var firstAudioFrameLogged = false

                try {
                while (syncRunning.get() && isCurrent(gen, sessionCancel)) {
                    var playedFrames = -1L
                    var isTrackPlaying = false
                    synchronized(trackLock) {
                        if (currentTrack === track) {
                            playedFrames = try {
                                readPlaybackPosition()
                            } catch (_: Exception) {
                                -1L
                            }
                            isTrackPlaying = try {
                                track.playState == AudioTrack.PLAYSTATE_PLAYING
                            } catch (_: Exception) {
                                false
                            }
                        }
                    }
                    if (playedFrames < 0L) break
                    applyTrackVolume(track)

                    if (isTrackPlaying && isCurrent(gen, sessionCancel)) {
                        if (!firstAudioFrameLogged && playedFrames > 0L) {
                            firstAudioFrameLogged = true
                            if (TtsDiagnostics.ENABLED) {
                                TtsDiagnostics.event(
                                    TtsTraceStage.FIRST_AUDIO_FRAME,
                                    currentMarker?.blockIndex ?: lastEnqueuedBlock,
                                    playedFrames,
                                    sampleRate.toLong(),
                                )
                            }
                        }
                        while (true) {
                            val head = pendingMarkers.peek() ?: break
                            // The head counts played frames; equality means this block is still unheard.
                            if (playedFrames > head.startFrame) {
                                if (!isCurrent(gen, sessionCancel)) break
                                pendingMarkers.poll()
                                queuedNextBlockAtomic.set(pendingMarkers.peek()?.blockIndex ?: -1)
                                currentMarker = head
                                currentTimeline = BionicTextHelper.buildWordTimeline(head.text)
                                lastWordStart = -1
                                lastWordEnd = -1
                                activeBlock.set(head.blockIndex)
                                confirmedAudibleBlock.set(head.blockIndex)
                                listener?.onActiveBlockChanged(head.blockIndex)
                                if (!pausedFlag.get()) listener?.onPlaybackStateChanged(true, false, playingLabel)
                            } else {
                                break
                            }
                        }

                        val cm = currentMarker
                        if (cm != null) {
                            val elapsed = (playedFrames - cm.startFrame).coerceAtLeast(0L)
                            val timedTrack = chapterTiming?.blocksById?.get(cm.blockIndex)
                                ?: cm.liveTiming?.track
                            activeTimingSourceValue = TimingSource.forTrack(timedTrack, currentTimeline.isNotEmpty())
                            if (timedTrack != null) {
                                val resolved = PlaybackTimingResolver.resolveAtBlockElapsed(timedTrack, cm.blockIndex, elapsed)
                                val ws = resolved.wordStart ?: -1
                                val we = resolved.wordEnd ?: -1
                                if (ws >= 0 && we > ws) {
                                    if (ws != lastWordStart || we != lastWordEnd) {
                                        lastWordStart = ws
                                        lastWordEnd = we
                                        listener?.onActiveWordChanged(cm.blockIndex, ws, we)
                                    }
                                } else if (lastWordStart >= 0 || lastWordEnd >= 0) {
                                    lastWordStart = -1
                                    lastWordEnd = -1
                                    listener?.onActiveWordChanged(cm.blockIndex, -1, -1)
                                }
                            } else if (currentTimeline.isNotEmpty()) {
                                val estFrames = ((cm.text.length / (14.5f * speed)) * sampleRate).toLong()
                                    .coerceAtLeast(sampleRate / 4L)
                                val durFrames = (blockSpeechFrames[cm.blockIndex] ?: estFrames).coerceAtLeast(1L)
                                val frac = (elapsed.toFloat() / durFrames.toFloat()).coerceIn(0f, 0.9999f)
                                val word = BionicTextHelper.findWordAt(currentTimeline, frac)
                                if (word != null && (word.start != lastWordStart || word.end != lastWordEnd)) {
                                    lastWordStart = word.start
                                    lastWordEnd = word.end
                                    listener?.onActiveWordChanged(cm.blockIndex, word.start, word.end)
                                }
                            }
                        }
                    }
                    try {
                        Thread.sleep(25)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                } finally {
                    currentMarker = null
                    pendingMarkers.clear()
                    if (TtsDiagnostics.ENABLED) TtsDiagnostics.leave()
                }
            }, "HolosSync")
            val syncStarted = trackOwner.publishSyncWorker(
                isCurrent = { isCurrent(gen, sessionCancel) },
                track = track,
                worker = sync,
            )
            if (syncStarted) {
                sync.start()
            }

            val prebuffer = PlaybackPrefill<PlaybackPacket>(sampleRate, prebufferMs)
            var playbackStarted = false
            var recovering = false

            fun holdTrackForRefill(): Boolean = synchronized(trackLock) {
                if (currentTrack !== track || pausedFlag.get() || !isCurrent(gen, sessionCancel) ||
                    track.playState != AudioTrack.PLAYSTATE_PLAYING
                ) return@synchronized false
                val played = try {
                    readPlaybackPosition()
                } catch (_: Exception) {
                    return@synchronized false
                }
                if (!prebuffer.trackDrained(totalFramesWritten, played)) return@synchronized false
                try {
                    // Keep unread PCM and its playback-head position.
                    track.pause()
                    trackWaitingForPcm = true
                    true
                } catch (_: IllegalStateException) {
                    false
                }
            }

            fun ensureTrackStarted(): Boolean {
                if (!focusGate.awaitGrant(gen, sessionCancel)) {
                    if (isCurrent(gen, sessionCancel)) {
                        sessionCancel.set(true)
                        playingFlag.set(false)
                        pausedFlag.set(false)
                        listener?.onPlaybackStateChanged(
                            false,
                            false,
                            AppStrings.t(appContext, "Не вдалося отримати аудіофокус", "Audio focus denied"),
                        )
                    }
                    return false
                }
                return synchronized(trackLock) {
                    if (currentTrack === track && isCurrent(gen, sessionCancel) &&
                        track.playState != AudioTrack.PLAYSTATE_PLAYING && !pausedFlag.get() && !trackWaitingForPcm
                    ) {
                        if (!trackHasPlayed) {
                            edgeGain = if (listeningPrefs.audioEdgeFadeEnabled) 0f else 1f
                            beginEdgeRamp(1f, listeningPrefs.audioEdgeFadeEnabled)
                            trackHasPlayed = true
                        }
                        applyTrackVolume(track)
                        track.play()
                    }
                    currentTrack === track && isCurrent(gen, sessionCancel) &&
                        track.playState == AudioTrack.PLAYSTATE_PLAYING
                }
            }

            fun writeAudioPacket(ap: PlaybackPacket.Audio, laterPrefillFrames: Int = 0): Boolean {
                if (!isCurrent(gen, sessionCancel)) return false
                val isNewOccurrence = ap.liveTiming != null && ap.liveTiming !== lastEnqueuedLiveTiming
                if (ap.blockIndex != lastEnqueuedBlock || isNewOccurrence) {
                    lastEnqueuedBlock = ap.blockIndex
                    lastEnqueuedLiveTiming = ap.liveTiming
                    val txt = blocks.getOrNull(ap.blockIndex)?.text.orEmpty()
                    pendingMarkers.add(BlockMarker(ap.blockIndex, totalFramesWritten, txt, ap.liveTiming))
                    if (isCurrent(gen, sessionCancel)) {
                        queuedNextBlockAtomic.set(pendingMarkers.peek()?.blockIndex ?: -1)
                    }
                }
                var offset = 0
                val total = ap.samples.size
                while (offset < total && isCurrent(gen, sessionCancel)) {
                    if (handleSleepExpiry(sessionCancel)) return false
                    if (!awaitUnpaused(gen, sessionCancel)) return false
                    if (!isCurrent(gen, sessionCancel)) return false
                    val w = try {
                        if (!ensureTrackStarted()) continue
                        traceTts(TtsTraceStage.TRACK_WRITE) {
                            track.write(ap.samples, offset, total - offset, AudioTrack.WRITE_BLOCKING)
                        }
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "AudioTrack.write failed", e)
                        if (isCurrent(gen, sessionCancel)) {
                            drainResult = AudioDrainResult.OUTPUT_ERROR
                            outputWriteFailed = true
                            sessionCancel.set(true)
                            queue.clear()
                            producer.interrupt()
                        }
                        return false
                    }
                    if (w < 0) {
                        Log.w(TAG, "AudioTrack.write returned error code $w")
                        if (isCurrent(gen, sessionCancel)) {
                            drainResult = AudioDrainResult.OUTPUT_ERROR
                            outputWriteFailed = true
                            sessionCancel.set(true)
                            queue.clear()
                            producer.interrupt()
                        }
                        return false
                    }
                    if (w == 0) {
                        Thread.sleep(10)
                    } else {
                        offset += w
                        totalFramesWritten += w.toLong()
                        if (TtsDiagnostics.ENABLED) {
                            if (firstWrite) {
                                firstWrite = false
                                TtsDiagnostics.event(TtsTraceStage.FIRST_WRITE, ap.blockIndex, totalFramesWritten, sampleRate.toLong())
                            }
                            sampleTrack(ap.blockIndex, laterPrefillFrames + total - offset)
                        }
                    }
                }
                return isCurrent(gen, sessionCancel)
            }

            fun flushPrebuffer(): Boolean {
                if (prebuffer.packets.isEmpty() && !recovering) return true
                // Start AudioTrack before any blocking write exceeding stopped buffer capacity (H13).
                if (!awaitUnpaused(gen, sessionCancel)) return false
                synchronized(trackLock) {
                    if (currentTrack === track) trackWaitingForPcm = false
                }
                var laterPrefillFrames = if (TtsDiagnostics.ENABLED) prebuffer.frames else 0
                for (packet in prebuffer.packets) {
                    if (!isCurrent(gen, sessionCancel)) return false
                    when (packet) {
                        is PlaybackPacket.Audio -> {
                            if (TtsDiagnostics.ENABLED) laterPrefillFrames -= packet.samples.size
                            if (!writeAudioPacket(packet, laterPrefillFrames)) {
                                return false
                            }
                        }
                        is PlaybackPacket.BlockEnd -> {
                            lastEnqueuedBlock = -1
                            lastEnqueuedLiveTiming = null
                        }
                        PlaybackPacket.ChapterEnd -> Unit
                    }
                }
                prebuffer.clear()
                playbackStarted = true
                if (!recovering) {
                    val ttfpMs = (SystemClock.elapsedRealtime() - sessionStartMs).coerceAtLeast(0L)
                    Log.i(
                        PERF_TAG,
                        String.format(
                            java.util.Locale.US,
                            "ttfp mode=%s ttfpMs=%d screenOn=%b emotion=%b flashSr=%b ep=%s",
                            perfModeTag, ttfpMs, isScreenInteractive(), perfEmotionOn, perfFlashSrOn, HolosEngineHolder.activeAccelerator,
                        ),
                    )
                    if (TtsDiagnostics.ENABLED) {
                        TtsDiagnostics.event(TtsTraceStage.FIRST_BUFFER, a = totalFramesWritten, b = sampleRate.toLong())
                    }
                } else if (TtsDiagnostics.ENABLED) {
                    TtsDiagnostics.event(TtsTraceStage.TRACK_REFILL, a = 0, b = totalFramesWritten, c = sampleRate.toLong())
                }
                if (recovering) {
                    listener?.onAudioBufferingChanged(gen, false)
                }
                recovering = false
                return true
            }

            try {
                while (isCurrent(gen, sessionCancel)) {
                    if (handleSleepExpiry(sessionCancel)) break

                    while (pausedFlag.get() && isCurrent(gen, sessionCancel)) {
                        if (handleSleepExpiry(sessionCancel)) break
                        if (!awaitUnpaused(gen, sessionCancel)) break
                    }
                    if (!isCurrent(gen, sessionCancel)) break

                    val takeStarted = if (TtsDiagnostics.ENABLED) TtsDiagnostics.now() else 0L
                    val packet = traceTts(TtsTraceStage.QUEUE_TAKE) { queue.poll(100, TimeUnit.MILLISECONDS) }
                    if (TtsDiagnostics.ENABLED) {
                        if (packet == null) {
                            if (emptySince == 0L) emptySince = takeStarted
                            val sampled = sampleTrack(lastEnqueuedBlock, prebuffer.frames)
                            val estimate = if (sampled >= 0L) sampled else remainingAudioTrackFrames()
                            TtsDiagnostics.event(
                                TtsTraceStage.QUEUE_EMPTY, lastEnqueuedBlock,
                                (TtsDiagnostics.now() - emptySince) / 1_000, estimate,
                                if (playbackStarted) 1L else 0L,
                            )
                        } else {
                            emptySince = 0L
                        }
                    }
                    if (packet == null) {
                        if (recoverFromStarvation && playbackStarted && holdTrackForRefill()) {
                            recovering = true
                            playbackStarted = false
                            listener?.onAudioBufferingChanged(gen, true)
                            if (TtsDiagnostics.ENABLED) {
                                TtsDiagnostics.event(TtsTraceStage.TRACK_REFILL, a = 1, b = totalFramesWritten, c = sampleRate.toLong())
                            }
                        }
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
                            val underruns = try { track.underrunCount } catch (_: Throwable) { legacyUnderruns }
                            val underrunDelta = (underruns - legacyUnderruns).coerceAtLeast(0)
                            legacyUnderruns = underruns
                            val played = try { readPlaybackPosition() } catch (_: Throwable) { 0L }
                            val queuedSamples = (genCounters.producedFrames.get() - played).coerceAtLeast(0L)
                            val queuedSec = queuedSamples.toDouble() / sampleRate.coerceAtLeast(1).toDouble()
                            Log.i(
                                PERF_TAG,
                                String.format(
                                    java.util.Locale.US,
                                    "play mode=%s block=%d queuedSec=%.2f underruns=%d(+%d) screenOn=%b emotion=%b flashSr=%b",
                                    perfModeTag, packet.blockIndex, queuedSec, underruns, underrunDelta,
                                    isScreenInteractive(), perfEmotionOn, perfFlashSrOn,
                                ),
                            )
                            if (TtsDiagnostics.ENABLED) sampleTrack(packet.blockIndex, prebuffer.frames)
                        }
                        is PlaybackPacket.ChapterEnd -> {
                            if (!playbackStarted && !flushPrebuffer()) break
                            if (!isCurrent(gen, sessionCancel)) break
                            if (android.os.Build.VERSION.SDK_INT < 31 && totalFramesWritten > 0L &&
                                totalFramesWritten < track.bufferSizeInFrames
                            ) {
                                track.setBufferSizeInFrames(totalFramesWritten.toInt())
                            }
                            drainResult = drainAudioTrack(
                                totalFramesWritten, sampleRate,
                                awaitPlayback = {
                                    isCurrent(gen, sessionCancel) && !handleSleepExpiry(sessionCancel) &&
                                        awaitUnpaused(gen, sessionCancel)
                                },
                                readPosition = {
                                    synchronized(trackLock) {
                                        if (currentTrack === track) readPlaybackPosition() else -1L
                                    }
                                },
                                waitForPoll = { Thread.sleep(it) },
                            )
                            break
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Stopped normally
            } catch (t: Throwable) {
                if (isCurrent(gen, sessionCancel)) {
                    listener?.onError(
                        AppStrings.t(appContext, "Помилка відтворення: ", "Playback error: ") +
                            (t.message ?: t.javaClass.simpleName)
                    )
                }
            } finally {
                if (drainResult == AudioDrainResult.OUTPUT_ERROR) {
                    sessionCancel.set(true)
                    queue.clear()
                    producer.interrupt()
                }
                onConsumerStopped?.invoke()
                syncRunning.set(false)
                if (syncStarted) {
                    sync.interrupt()
                    try { sync.join(120) } catch (_: Exception) {}
                }
                pendingMarkers.clear()
                trackOwner.releaseOwnership(track, if (syncStarted) sync else null)
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
                if (sessionGen.get() == gen) {
                    listener?.onAudioBufferingChanged(gen, false)
                    playingFlag.set(false)
                    pausedFlag.set(false)
                    queuedNextBlockAtomic.set(-1)
                    drainResult.dispatch(
                        cancelled = !isCurrent(gen, sessionCancel) && !outputWriteFailed,
                        timer = sleepTracker,
                        onComplete = { finishChapter(gen, sessionCancel, it) },
                        onStopped = { outputError ->
                            listener?.onPlaybackStateChanged(
                                false,
                                false,
                                AppStrings.t(appContext, "Зупинено", "Stopped"),
                            )
                            if (outputError && sessionGen.get() == gen) {
                                listener?.onError(AppStrings.t(appContext, "Помилка аудіовиходу", "Audio output error"))
                            }
                        },
                    )
                }
            }
        }, "HolosConsumer")

        if (!isCurrent(gen, sessionCancel)) {
            onProducerNotStarted?.invoke()
            return
        }
        producer.priority = (Thread.NORM_PRIORITY + 1).coerceAtMost(Thread.MAX_PRIORITY)
        cons.priority = (Thread.MAX_PRIORITY - 1).coerceAtLeast(Thread.NORM_PRIORITY)
        producerThread = producer
        consumerThread = cons
        producer.start()
        cons.start()
    }

    private fun offerBlocking(
        queue: LinkedBlockingQueue<PlaybackPacket>,
        packet: PlaybackPacket,
        gen: Long,
        sessionCancel: AtomicBoolean,
    ) {
        while (isCurrent(gen, sessionCancel)) {
            try {
                if (traceTts(TtsTraceStage.QUEUE_PUT) { queue.offer(packet, 100, TimeUnit.MILLISECONDS) }) return
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun isCurrent(gen: Long, sessionCancel: AtomicBoolean): Boolean =
        !sessionCancel.get() && sessionGen.get() == gen


    private fun signalPauseWaiters() {
        pauseLock.withLock { pauseChanged.signalAll() }
    }

    private fun shouldSmartRewind(): Boolean =
        listeningPrefs.smartResumeEnabled && pausedAtElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - pausedAtElapsedMs >= PlaybackGain.SMART_RESUME_MS

    // Called under trackLock.
    private fun beginEdgeRamp(to: Float, fade: Boolean) {
        edgeFrom = if (fade) edgeGain else to
        edgeTo = to
        edgeStartedAt = SystemClock.elapsedRealtime()
        if (!fade) edgeGain = to
    }

    private fun applyTrackVolume(track: AudioTrack) {
        synchronized(trackLock) {
            if (currentTrack !== track) return
            val fade = listeningPrefs.audioEdgeFadeEnabled
            edgeGain = if (fade) PlaybackGain.edge(edgeFrom, edgeTo, SystemClock.elapsedRealtime() - edgeStartedAt) else edgeTo
            val extDeadline = externalSleepDeadlineElapsedMs
            val hasSleepDeadline = extDeadline > 0L || sleepTracker.hasActiveDeadline()
            val sleepRemainingMs = if (extDeadline > 0L) {
                (extDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            } else {
                sleepTracker.remainingMs()
            }
            val sleepGain = PlaybackGain.sleepFade(
                hasSleepDeadline, sleepRemainingMs, listeningPrefs.sleepFadeEnabled,
            )
            val gain = PlaybackGain.combined(edgeGain, sleepGain)
            if (gain != lastAppliedGain) {
                lastAppliedGain = gain
                try { track.setVolume(gain) } catch (_: Exception) {}
            }
            if (pausedFlag.get() && edgeGain <= 0.02f && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                try { track.pause() } catch (_: Exception) {}
            }
        }
    }

    private fun awaitUnpaused(gen: Long, sessionCancel: AtomicBoolean): Boolean {
        while (pausedFlag.get() && isCurrent(gen, sessionCancel)) {
            if (handleSleepExpiry(sessionCancel)) return false
            pauseLock.withLock {
                if (pausedFlag.get() && isCurrent(gen, sessionCancel)) {
                    try {
                        pauseChanged.await(400, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return false
                    }
                }
            }
        }
        return isCurrent(gen, sessionCancel)
    }

    override fun resumeIfPaused(): Boolean {
        if (!playingFlag.get() || !pausedFlag.get()) return false
        return !togglePause()
    }

    override fun togglePause(immediate: Boolean): Boolean {
        if (!playingFlag.get()) return false
        val nowPaused = !pausedFlag.get()
        if (!nowPaused) internalPreviewAudio.bookPlaybackRequested()
        if (!nowPaused && consumeSleepDeadline()) {
            activeCancel?.set(true)
            stop()
            listener?.onPlaybackStateChanged(false, false, AppStrings.t(appContext, "Таймер сну завершено", "Sleep timer finished"))
            return true
        }
        if (!nowPaused) {
            val deferredSeek = pendingPausedSeek
            if (deferredSeek != null) {
                pendingPausedSeek = null
                startFrom(
                    blocks = deferredSeek.blocks,
                    startBlockIndex = deferredSeek.startBlockIndex,
                    offlineWavFile = deferredSeek.offlineWavFile,
                    requireFocusGrant = false,
                    remoteCacheBook = deferredSeek.remoteCacheBook,
                    bookLanguage = deferredSeek.bookLanguage,
                    allowMeteredPcmFallbackOnce = deferredSeek.allowMeteredPcmFallbackOnce,
                    offlineOnly = deferredSeek.offlineOnly,
                )
                return false
            }
        }
        val rewindListener = listener
        if (!nowPaused && rewindListener != null && shouldSmartRewind()) {
            // Keep an explicit WAV available until the reader resolves this same-chapter restart.
            if (explicitLocalSource == null) stop()
            rewindListener.onLongResumeRewind(sessionGen.get())
            return false
        }
        synchronized(trackLock) {
            val fade = !immediate && listeningPrefs.audioEdgeFadeEnabled
            pausedFlag.set(nowPaused)
            pausedAtElapsedMs = if (nowPaused) SystemClock.elapsedRealtime() else 0L
            beginEdgeRamp(if (nowPaused) 0f else 1f, fade)
            val track = currentTrack
            if (track != null) {
                try {
                    if (nowPaused && !fade) track.pause()
                    applyTrackVolume(track)
                    if (!nowPaused && trackHasPlayed && !trackWaitingForPcm &&
                        focusGate.currentState(sessionGen.get()) == PlaybackFocusGate.State.GRANTED
                    ) {
                        track.play()
                    }
                } catch (_: Exception) {}
            }
        }
        signalPauseWaiters()
        if (nowPaused) {
            listener?.onPlaybackStateChanged(true, true, AppStrings.t(appContext, "Пауза", "Paused"))
        } else {
            listener?.onPlaybackStateChanged(true, false, AppStrings.t(appContext, "Озвучення…", "Playing…"))
        }
        return nowPaused
    }

    override fun pauseIfPlaying(immediate: Boolean) {
        if (!playingFlag.get()) return
        if (!pausedFlag.get()) {
            togglePause(immediate)
        } else if (immediate) {
            synchronized(trackLock) {
                beginEdgeRamp(0f, fade = false)
                currentTrack?.let { applyTrackVolume(it) }
            }
        }
    }

    override fun close() {
        listener = null
        sleepTracker.clear()
        stop()
        sleepScheduler.shutdownNow()
    }

    /**
     * Repositions a paused TTS or pinned-offline-WAV session without emitting an intermediate
     * Playing state or starting audio synthesis/playback until explicit Resume.
     */
    fun seekWhilePaused(
        blocks: List<ReaderBlock>,
        startBlockIndex: Int,
        offlineWavFile: File? = null,
        remoteCacheBook: Pair<String, Int>? = null,
        bookLanguage: String? = null,
        allowMeteredPcmFallbackOnce: Boolean = false,
        offlineOnly: Boolean = false,
    ): Long {
        if (!playingFlag.get() || !pausedFlag.get() || blocks.isEmpty()) return 0L
        val prevGen = sessionGen.get()
        val gen = sessionGen.incrementAndGet()
        focusGate.cancel(prevGen)
        scheduleSleepDeadline(gen, null)
        activeCancel?.set(true)
        activeCancel = null
        activeRemote?.disconnect()
        activeRemote = null
        queuedNextBlockAtomic.set(-1)
        activeFlashSrPipeline?.cancel()
        activeFlashSrPipeline = null
        if (TtsDiagnostics.ENABLED) {
            TtsDiagnostics.stopSystemSampler(diagnosticSystemSession)
            diagnosticSystemSession = 0L
        }
        synchronized(trackLock) {
            try {
                currentTrack?.pause()
                currentTrack?.flush()
            } catch (_: Exception) {
            }
        }
        initThread?.interrupt()
        producerThread?.interrupt()
        consumerThread?.interrupt()
        trackOwner.interruptAndDetachSync()
        initThread = null
        producerThread = null
        consumerThread = null
        explicitLocalSource = if (offlineOnly && offlineWavFile != null && remoteCacheBook != null) {
            ExplicitLocalSource(gen, remoteCacheBook, offlineWavFile)
        } else {
            null
        }
        val clampedIdx = startBlockIndex.coerceIn(0, blocks.lastIndex)
        pendingPausedSeek = PendingPausedSeek(
            blocks = blocks.toList(),
            startBlockIndex = clampedIdx,
            offlineWavFile = offlineWavFile,
            remoteCacheBook = remoteCacheBook,
            bookLanguage = bookLanguage,
            allowMeteredPcmFallbackOnce = allowMeteredPcmFallbackOnce,
            offlineOnly = offlineOnly,
        )
        playingFlag.set(true)
        pausedFlag.set(true)
        pausedAtElapsedMs = SystemClock.elapsedRealtime()
        listener?.onPlaybackStateChanged(
            isPlaying = true,
            isPaused = true,
            statusText = AppStrings.t(appContext, "Пауза", "Paused"),
        )
        return gen
    }

    /** Non-blocking stop: signals cancellation and interrupts worker threads without stalling the UI thread. */
    override fun stop() {
        val prevGen = sessionGen.get()
        sessionGen.incrementAndGet()
        explicitLocalSource = null
        pendingPausedSeek = null
        focusGate.cancel(prevGen)
        scheduleSleepDeadline(sessionGen.get(), null)
        activeCancel?.set(true)
        activeCancel = null
        activeRemote?.disconnect()
        activeRemote = null
        queuedNextBlockAtomic.set(-1)
        activeFlashSrPipeline?.cancel()
        activeFlashSrPipeline = null
        if (TtsDiagnostics.ENABLED) {
            TtsDiagnostics.stopSystemSampler(diagnosticSystemSession)
            diagnosticSystemSession = 0L
        }
        pausedFlag.set(false)
        pausedAtElapsedMs = 0L
        signalPauseWaiters()
        synchronized(trackLock) {
            try {
                currentTrack?.pause()
                currentTrack?.flush()
            } catch (_: Exception) {
            }
        }
        initThread?.interrupt()
        producerThread?.interrupt()
        consumerThread?.interrupt()
        trackOwner.interruptAndDetachSync()
        initThread = null
        producerThread = null
        consumerThread = null
        playingFlag.set(false)
        lastEffectiveTransport = null
        listener?.onEffectiveTransportChanged(null)
    }

    private fun playableReserveMs(sampleRate: Int): Long = activeCounters.playableReserveMs(sampleRate)

    private fun isScreenInteractive(): Boolean = try {
        appContext.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    } catch (_: Throwable) {
        true
    }

    companion object {
        private val emotionWorker = ThreadPoolExecutor(
            0, 1, 20L, TimeUnit.SECONDS, SynchronousQueue(),
            { task ->
                Thread({
                    try {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    } catch (_: SecurityException) {
                        // Continue with the default priority if the device forbids changing it.
                    }
                    task.run()
                }, "HolosLiveEmotion")
            },
        )

        private const val MIN_EMOTION_COLD_INIT_RESERVE_MS = 4_000L

        private const val TAG = "TtsPlaybackController"

        private const val PERF_TAG = "HolosPerf"

        fun offlineDir(context: Context): File =
            File(context.applicationContext.filesDir, "offline_chapters").apply { mkdirs() }

        /**
         * Builds a deterministic offline chapter WAV filename incorporating voice, speed,
         * adaptive mode, and user stress overrides timestamp so stale renders are never played.
         */
        fun addonRevisionFingerprint(context: Context, addonId: OnnxAddonId): String {
            if (!OnnxAddonManager.isAddonReady(context, addonId)) return ""
            val dir = OnnxAddonManager.getAddonDir(context, addonId)
            return OnnxAddonCatalog.byId(addonId).requiredFiles.joinToString(",") { rel ->
                val f = File(dir, rel)
                "${rel}:${f.length()}:${f.lastModified()}"
            }
        }

        internal fun resolveOfflineSnapshot(
            context: Context,
            prefs: ReaderPreferences,
            effectiveModelOverride: TtsModelId? = null,
            flashSrActiveOverride: Boolean? = null,
            emotionActiveOverride: Boolean? = null,
            contextualStressActiveOverride: Boolean? = null,
            voicePlan: AdaptiveVoicePlan = AdaptiveVoicePlan.capture(context, prefs),
            runtimeRevisionOverride: String? = null,
        ): AudioCacheRecipe.ResolvedSynthesisSnapshot {
            val appCtx = context.applicationContext
            val requestedModel = prefs.selectedTtsModelId
            val effectiveModel = effectiveModelOverride
                ?: if (LiteRtBundle.canSelect(appCtx, prefs, requestedModel) || HolosModelManager.isModelReady(appCtx, requestedModel)) requestedModel
                else HolosModelManager.downloadedModels(appCtx).firstOrNull() ?: requestedModel

            val isHolosFamily = effectiveModel != TtsModelId.SUPERTONIC_3 ||
                voicePlan.assignments.values.any { it.model != TtsModelId.SUPERTONIC_3 }
            val flashSrActive = flashSrActiveOverride
                ?: (isHolosFamily && prefs.flashSrEnabled && OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.FLASH_SR))
            val emotionActive = emotionActiveOverride
                ?: (prefs.emotionPacingEnabled && OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.UK_EMOTION))
            val contextualActive = contextualStressActiveOverride
                ?: (prefs.contextualStressEnabled && OnnxAddonManager.isAddonReady(appCtx, OnnxAddonId.CONTEXTUAL_STRESS))

            val stressFile = HolosEngineHolder.getUserStressFile(appCtx)
            val customVoicesDir = HolosEngineHolder.getCustomVoicesDir(appCtx)
            val voiceFp: (String?) -> String = { v ->
                if (v != null && v.startsWith(CustomVoiceLoader.CUSTOM_PREFIX)) {
                    val f = File(customVoicesDir, "${v.removePrefix(CustomVoiceLoader.CUSTOM_PREFIX)}.bin")
                    if (f.isFile) "${f.length()}:${f.lastModified()}" else "missing"
                } else ""
            }
            val snapshot = AudioCacheRecipe.resolve(
                parserVersion = com.holos.reader.epub.EpubStreamingParser.PARSER_VERSION,
                requestedModelId = requestedModel.id,
                effectiveModelId = effectiveModel.id,
                selectedVoice = voicePlan.narrator,
                adaptiveVoicesEnabled = voicePlan.enabled,
                systemVoice = voicePlan.system,
                dialogueVoice = voicePlan.dialogue,
                voiceFingerprintProvider = voiceFp,
                speechSpeed = prefs.speechSpeed,
                supertonicSteps = prefs.supertonicSteps,
                supertonicEnglishPronunciation = prefs.supertonicEnglishPronunciation,
                flashSrActive = flashSrActive,
                flashSrRevision = if (flashSrActive) {
                    "${com.holos.tts.FlashSrOnnx.PROCESSING_REVISION}:${addonRevisionFingerprint(appCtx, OnnxAddonId.FLASH_SR)}"
                } else "",
                emotionActive = emotionActive,
                emotionRevision = if (emotionActive) addonRevisionFingerprint(appCtx, OnnxAddonId.UK_EMOTION) else "",
                contextualStressActive = contextualActive,
                contextualStressRevision = if (contextualActive) addonRevisionFingerprint(appCtx, OnnxAddonId.CONTEXTUAL_STRESS) else "",
                stressOverridesMtime = stressFile.lastModified(),
                stressOverridesSize = stressFile.length(),
            )
            val roleIdentity = voicePlan.assignments.entries.joinToString("|") { (role, assignment) ->
                val voice = assignment.voice
                "${role.name}:${assignment.model.id}:${voice.length}:$voice:${voiceFp(voice)}"
            }
            val runtime = runtimeRevisionOverride ?: LiteRtBundle.CACHE_REVISION.takeIf {
                LiteRtBundle.canSelect(appCtx, prefs, effectiveModel) ||
                    voicePlan.assignments.values.any { LiteRtBundle.canSelect(appCtx, prefs, it.model) }
            }.orEmpty()
            return snapshot.copy(recipe = snapshot.recipe.copy(adaptiveRoleAssignments = roleIdentity, runtimeRevision = runtime))
        }

        fun offlineChapterFile(context: Context, bookId: String, chapterIndex: Int, recipe: AudioCacheRecipe): File {
            return File(offlineDir(context), "${bookId}_ch${chapterIndex}_${recipe.cacheKeyHex()}.wav")
        }

        fun offlineChapterFile(
            context: Context,
            bookId: String,
            chapterIndex: Int,
            prefs: ReaderPreferences,
            blocks: List<ReaderBlock> = emptyList(),
        ): File {
            val snapshot = resolveOfflineSnapshot(context, prefs)
            val digest = if (blocks.isNotEmpty()) AudioCacheRecipe.chapterContentDigest(blocks) else ""
            val recipe = if (digest.isNotEmpty()) snapshot.recipe.copy(chapterContentDigest = digest) else snapshot.recipe
            return offlineChapterFile(context, bookId, chapterIndex, recipe)
        }

        fun offlineChapterCandidates(
            context: Context,
            bookId: String,
            chapterIndex: Int,
            prefs: ReaderPreferences,
            blocks: List<ReaderBlock> = emptyList(),
        ): List<File> {
            val snapshot = resolveOfflineSnapshot(context, prefs)
            val digest = if (blocks.isNotEmpty()) AudioCacheRecipe.chapterContentDigest(blocks) else ""
            val primaryRecipe = if (digest.isNotEmpty()) snapshot.recipe.copy(chapterContentDigest = digest) else snapshot.recipe
            val primaryFile = offlineChapterFile(context, bookId, chapterIndex, primaryRecipe)
            if (primaryRecipe.runtimeRevision.isEmpty()) return listOf(primaryFile)
            val onnxFallbackRecipe = primaryRecipe.copy(runtimeRevision = "")
            val onnxFallbackFile = offlineChapterFile(context, bookId, chapterIndex, onnxFallbackRecipe)
            return if (onnxFallbackFile.absolutePath == primaryFile.absolutePath) {
                listOf(primaryFile)
            } else {
                listOf(primaryFile, onnxFallbackFile)
            }
        }

        fun resolveValidOfflineChapterFile(
            context: Context,
            bookId: String,
            chapterIndex: Int,
            prefs: ReaderPreferences,
            blocks: List<ReaderBlock>,
        ): File? {
            val spokenIds = NarrationPlan.spokenBlockIds(blocks)
            if (spokenIds.isEmpty()) return null
            val digest = AudioCacheRecipe.chapterContentDigest(blocks).takeIf { it.isNotEmpty() }
            return offlineChapterCandidates(context, bookId, chapterIndex, prefs, blocks).firstOrNull { candidate ->
                OfflineAudioCache.validate(candidate, spokenIds, digest) != null
            }
        }

        fun writeOfflineIndex(idxFile: File, entries: List<OfflineBlockIndex>) {
            val sb = StringBuilder()
            for (e in entries) {
                sb.append(e.blockIndex).append('\t')
                    .append(e.startSample).append('\t')
                    .append(e.speechSamples).append('\n')
            }
            idxFile.writeText(sb.toString(), Charsets.UTF_8)
        }

        fun readOfflineIndex(idxFile: File): List<OfflineBlockIndex> {
            return try {
                idxFile.readLines(Charsets.UTF_8).mapNotNull { line ->
                    val parts = line.split('\t')
                    if (parts.size >= 3) {
                        val b = parts[0].toIntOrNull() ?: return@mapNotNull null
                        val st = parts[1].toLongOrNull() ?: return@mapNotNull null
                        val sp = parts[2].toLongOrNull() ?: return@mapNotNull null
                        OfflineBlockIndex(b, st, sp)
                    } else null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read offline index $idxFile", e)
                emptyList()
            }
        }

        private fun readWavSampleRate(wavFile: File): Int {
            return try {
                RandomAccessFile(wavFile, "r").use { raf ->
                    val hdr = ByteArray(28)
                    if (raf.read(hdr) == 28) {
                        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                        val sr = bb.getInt(24)
                        if (sr in 8000..96000) sr else 24000
                    } else 24000
                }
            } catch (_: Exception) {
                24000
            }
        }
    }
}

/**
 * R417: Shared offline remote chapter cache resolver used by both offline Play and M4B export so
 * adaptive plans, FlashSR, Emotion (prepared-block and paragraph-pacing), contextual stress, and
 * narration controls always select the exact same validated WAV generation.
 */
internal fun resolveRemoteOfflineChapterFile(
    offlineDir: File,
    bookId: String,
    chapterIndex: Int,
    origin: com.holos.reader.remote.ReaderOrigin,
    speed: Float,
    blocks: List<ReaderBlock>,
    adaptivePlan: ReaderAdaptivePlan?,
    flashSr: ReaderFlashSrProfile?,
    emotion: ReaderEmotionProfile?,
    contextualStress: ReaderContextualStressProfile?,
    primaryVoice: String?,
    pronunciationRevision: String?,
    legacyAdaptiveFingerprint: String? = null,
    narrationControl: ReaderNarrationControl? = null,
    singleVoiceProfile: ReaderSingleVoiceProfile? = null,
    legacyFlashSrCacheKey: String? = null,
): File? = runCatching {
    val effectivePronRev = contextualPronunciationRevision(pronunciationRevision, contextualStress)
    if (emotion != null && !emotion.paragraphPacing) {
        if (narrationControl?.isActive == true) return@runCatching null
        ReaderEmotionCache(
            offlineDir,
            bookId,
            chapterIndex,
            origin,
            emotionSpeedMilli(speed),
            blocks,
            emotion,
            adaptivePlan,
            checkNotNull(primaryVoice),
            effectivePronRev,
        ).find()
    } else {
        ReaderChapterCache(
            offlineDir,
            bookId,
            chapterIndex,
            origin,
            speed,
            blocks,
            adaptivePlan.takeIf { flashSr == null },
            flashSr,
            effectivePronRev,
            emotionPacing = emotion?.takeIf { it.paragraphPacing },
            legacyAdaptiveFingerprint = legacyAdaptiveFingerprint.takeIf { flashSr == null },
            narrationControl = narrationControl,
            singleVoiceProfile = singleVoiceProfile.takeIf { adaptivePlan == null && flashSr == null },
            legacyFlashSrCacheKey = legacyFlashSrCacheKey.takeIf { flashSr?.combinedPlan != null },
        ).find()
    }
}.getOrNull()

internal fun formatRemotePlayErrorDetail(
    error: ReaderApiException?,
    emotionActive: Boolean,
    contextualStressUnavailable: () -> String = { "" },
    narrationControlsUnavailable: () -> String = { "" },
    tr: (uk: String, en: String) -> String,
): String {
    if (emotionActive && ((error?.httpStatus == 422 && error.problem == ReaderApiProblem.SERVER) ||
        error?.problem == ReaderApiProblem.PREPARATION_FAILED)
    ) {
        return tr(
            "Ритм емоцій підтримує лише короткі підготовлені блоки. Озвучення не перемкнулося автоматично.",
            "Emotion Pacing supports only short prepared blocks. Narration did not switch automatically.",
        )
    }
    return when (error?.problem) {
        ReaderApiProblem.AUTHENTICATION -> tr("Сервер відхилив токен.", "The server rejected the token.")
        ReaderApiProblem.DIRECT_LAN_REQUIRED -> tr(
            "Сервер без HTTPS потребує тієї самої локальної мережі Wi-Fi або Ethernet.",
            "A server without HTTPS requires the same local Wi-Fi or Ethernet network.",
        )
        ReaderApiProblem.TLS -> tr("Не вдалося перевірити HTTPS.", "Could not verify HTTPS.")
        ReaderApiProblem.BUSY -> tr("Сервер зайнятий.", "The server is busy.")
        ReaderApiProblem.RECIPE_CHANGED -> tr(
            "Голос або рецепт сервера змінився. Перевірте сервер та налаштування голосу й модулів.",
            "The server voice or recipe changed. Test the connection and review voice and add-on settings.",
        )
        ReaderApiProblem.PREPARED_UNAVAILABLE -> tr(
            "Цей сервер не підтримує підготовлений текст Reader. Оновіть сервер або використайте локальне озвучення.",
            "This server does not support prepared Reader text. Update the server or use on-device narration.",
        )
        ReaderApiProblem.PREPARATION_FAILED -> tr(
            "Не вдалося підготувати текст. Перевірте словник наголосів.",
            "Could not prepare the text. Check the pronunciation dictionary.",
        )
        ReaderApiProblem.CONTEXTUAL_STRESS_UNAVAILABLE -> contextualStressUnavailable()
        ReaderApiProblem.EMOTION_UNAVAILABLE -> tr(
            "Динамічні емоції недоступні на сервері. Перевірте сервер або вимкніть їх у налаштуваннях.",
            "Dynamic Emotions is unavailable on this server. Test the connection or turn it off in settings.",
        )
        ReaderApiProblem.CONTEXTUAL_STRESS_REJECTED -> tr(
            "Не вдалося перевірити результат контекстних наголосів. Повторіть або вимкніть режим у налаштуваннях.",
            "Could not verify Contextual Stress. Retry or turn it off in settings.",
        )
        ReaderApiProblem.ADAPTIVE_UNAVAILABLE -> if (error.errorCode == "adaptive_voice_unavailable") {
            tr(
                "Вибраний адаптивний голос більше недоступний на сервері. Оновіть каталог сервера й виберіть інший голос.",
                "The selected adaptive voice is no longer available on the server. Refresh the server catalog and choose another voice.",
            )
        } else {
            tr(
                "Адаптивні голоси недоступні на сервері. Вимкніть їх або виберіть локальне озвучення.",
                "Adaptive voices are unavailable remotely. Turn them off or use on-device narration.",
            )
        }
        ReaderApiProblem.PRIVATE_VOICE_UNAVAILABLE -> tr(
            "Вибраний власний голос більше недоступний на сервері. Оновіть каталог сервера й виберіть заміну.",
            "The selected private voice is no longer available on the server. Refresh the server catalog and choose a replacement.",
        )
        ReaderApiProblem.AUDIO_ADDON_UNAVAILABLE -> tr(
            "Модуль FlashSR недоступний на сервері. Перевірте з’єднання із сервером або вимкніть FlashSR у налаштуваннях.",
            "FlashSR is unavailable on the server. Retest the server or disable FlashSR in Settings.",
        )
        ReaderApiProblem.NO_SPEECH -> tr(
            "Вибраний голос сервера не створив мовлення для поточного тексту. Перевірте або змініть вибраний голос.",
            "The selected server voice produced no speech for the current text. Check or change the selected voice.",
        )
        ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED -> tr(
            "Економія трафіку блокує стиснення без Opus у лімітованій мережі. Увімкніть Wi-Fi або оновіть сервер.",
            "Data Saver blocks uncompressed PCM fallback on a metered network. Switch to Wi-Fi or update the server.",
        )
        ReaderApiProblem.OPUS_STREAM_INTERRUPTED -> tr(
            "Потік Ogg Opus перервано посеред відтворення. Перевірте з’єднання й спробуйте ще раз.",
            "The Ogg Opus stream was interrupted mid-playback. Check your connection and try again.",
        )
        ReaderApiProblem.NARRATION_CONTROLS_UNAVAILABLE -> narrationControlsUnavailable()
        ReaderApiProblem.NARRATION_CONTROLS_INVALID -> tr(
            "Параметри дикції виходять за межі сервера. Перевірте налаштування озвучення.",
            "Narration controls are outside the server limits. Review narration settings.",
        )
        else -> tr("Перевірте з’єднання й налаштування сервера.", "Check your connection and server settings.")
    }
}

internal fun resolveMeteredPcmConsentResumeBlock(
    startBlock: Int,
    confirmedAudibleBlock: Int,
): Int = if (confirmedAudibleBlock >= 0) confirmedAudibleBlock else startBlock

/**
 * R622: Under metered Data Saver, when the selected native live profile does not support Ogg Opus
 * (e.g. Supertonic 44.1 kHz) but the server advertises a verified 48 kHz Opus-capable mixedVoiceCatalog
 * covering every selected role, prefer the Opus-capable mixed profile for live chapter Play so it
 * streams Opus instead of failing with OPUS_DATA_SAVER_BLOCKED.
 */
internal fun resolveLiveAdaptivePlanForTransport(
    capabilities: com.holos.reader.remote.ReaderCapabilities,
    adaptivePlan: ReaderAdaptivePlan?,
    flashSr: ReaderFlashSrProfile?,
    narrationControl: ReaderNarrationControl? = null,
    liveTransportPolicy: LiveTransportPolicy,
    networkCost: NetworkCost,
    deviceHasOpusDecoder: Boolean,
    allowMeteredPcmFallback: Boolean,
): ReaderAdaptivePlan? {
    if (flashSr != null) return adaptivePlan
    if (liveTransportPolicy != LiveTransportPolicy.DATA_SAVER ||
        networkCost == NetworkCost.UNMETERED_WIFI ||
        allowMeteredPcmFallback ||
        !deviceHasOpusDecoder
    ) {
        return adaptivePlan
    }
    fun supportsOpus(voice: com.holos.reader.remote.ReaderVoice?): Boolean =
        voice != null && voice.supportsOggOpus && (voice.sampleRate == 24000 || voice.sampleRate == 48000)

    val currentAllOpus = if (adaptivePlan != null) {
        val currentCatalog = adaptivePlan.catalog(capabilities, flash = false, offline = false)
        currentCatalog != null && adaptivePlan.voiceIds.all { id -> supportsOpus(currentCatalog.live[id]) }
    } else {
        supportsOpus(capabilities.live)
    }
    if (currentAllOpus) return adaptivePlan

    val mixed = capabilities.mixedVoices ?: return adaptivePlan
    val targetIds = adaptivePlan?.voiceIds ?: List(3) { capabilities.live.voice }
    val mixedPlan = mixed.choices()?.plan(targetIds) ?: return adaptivePlan
    if (!targetIds.all { id ->
            val v = mixed.live[id]
            v != null && v.acceptsPreparedText && supportsOpus(v)
        }
    ) {
        return adaptivePlan
    }
    if (narrationControl?.isActive == true) {
        val controlCap = com.holos.reader.remote.effectiveNarrationControlsCapability(
            capabilities, mixedPlan, flashSr = null, includeOffline = false,
        )
        if (controlCap == null || controlCap.recipe != narrationControl.recipe || !controlCap.supports(narrationControl)) {
            return adaptivePlan
        }
    }
    return mixedPlan
}

internal fun resolveEmotionPcmLiveTransport(
    policy: LiveTransportPolicy,
    networkCost: NetworkCost,
    allowMeteredPcmFallback: Boolean,
): EffectiveLiveTransport {
    val decision = ReaderOpusNegotiator.chooseLiveFormat(
        policy = policy,
        serverSupportsOpus = false,
        deviceHasOpusDecoder = false,
        networkCost = networkCost,
        allowMeteredPcmFallback = allowMeteredPcmFallback,
    )
    val selected = when (decision) {
        is LiveFormatDecision.Blocked -> throw ReaderApiException(ReaderApiProblem.OPUS_DATA_SAVER_BLOCKED)
        is LiveFormatDecision.Selected -> decision
    }
    return EffectiveLiveTransport(
        format = LiveAudioFormat.PCM_S16LE,
        sampleRate = EMOTION_LAB_RATE,
        bitrateBps = null,
        policy = policy,
        networkCost = networkCost,
        fellBackToPcm = selected.fellBackToPcm,
        userApprovedMeteredFallback = selected.userApprovedMeteredFallback,
    )
}

internal enum class TtsSpeedChangeAction {
    APPLY_MEDIA_OVERLAY_SPEED,
    KEEP_FIXED_RATE_PLAYBACK,
    RESTART_LIVE_AT_ACTIVE_BLOCK,
    STOP_PAUSED_LIVE_TTS,
    IDLE_NO_PLAYBACK,
}

internal fun resolveTtsSpeedChangeAction(
    isMediaOverlayPlaying: Boolean,
    isTtsPlaying: Boolean,
    isTtsPaused: Boolean,
    isPinnedOfflinePlayback: Boolean,
): TtsSpeedChangeAction = when {
    isMediaOverlayPlaying -> TtsSpeedChangeAction.APPLY_MEDIA_OVERLAY_SPEED
    isTtsPlaying && isPinnedOfflinePlayback -> TtsSpeedChangeAction.KEEP_FIXED_RATE_PLAYBACK
    isTtsPlaying && !isTtsPaused -> TtsSpeedChangeAction.RESTART_LIVE_AT_ACTIVE_BLOCK
    isTtsPlaying && isTtsPaused -> TtsSpeedChangeAction.STOP_PAUSED_LIVE_TTS
    else -> TtsSpeedChangeAction.IDLE_NO_PLAYBACK
}

internal fun resolveEffectivePlaybackSpeed(
    isPinnedFixedRate: Boolean,
    preferredSpeed: Float,
): Float = if (isPinnedFixedRate) 1.0f else preferredSpeed
