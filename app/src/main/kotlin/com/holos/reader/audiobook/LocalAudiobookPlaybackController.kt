package com.holos.reader.audiobook

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.holos.reader.epub.BookDatabase
import com.holos.reader.tts.ActivityModality
import com.holos.reader.tts.MediaPlaybackController
import com.holos.reader.tts.ProgressEvent
import com.holos.reader.tts.ReaderAudioService
import com.holos.reader.tts.ReaderPreferences
import com.holos.reader.tts.ReadingSessionTracker
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface AudiobookPlayerBackend {
    val isPlaying: Boolean
    val currentPositionMs: Long
    val durationMs: Long
    fun seekTo(ms: Long)
    fun setSpeed(speed: Float)
    fun start()
    fun pause()
    fun stop()
    fun release()
    fun setOnCompletionListener(listener: () -> Unit)
    fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean)
}

internal interface AudiobookPlayerFactory {
    fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend
}

internal interface AudiobookScheduler {
    fun post(action: Runnable)
    fun postDelayed(action: Runnable, delayMs: Long)
    fun removeCallbacks(action: Runnable)
}

internal interface AudiobookServiceBridge {
    fun bind(
        controller: LocalAudiobookPlaybackController,
        onSkipNext: () -> Unit,
        onSkipPrev: () -> Unit,
        onSeekFraction: (Float) -> Unit,
    )
    fun start(
        title: String,
        subtitle: String,
        bookId: String,
        album: String,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
        sessionGen: Long,
    )
    fun refresh(
        title: String,
        subtitle: String,
        album: String,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
    )
    fun requestResume()
    fun releaseIfOwner(controller: LocalAudiobookPlaybackController, stopService: Boolean)
}

internal interface AudiobookStatePersistence {
    fun load(bookId: String): AudiobookPlaybackState?
    fun save(state: AudiobookPlaybackState, syncCommit: Boolean)
}

/** R877: Restored database progress used when a legacy backup has no millisecond checkpoint. */
data class AudiobookFallbackProgress(
    val chapterIndex: Int,
    val globalSeconds: Int,
    val completed: Boolean = false,
)

internal fun interface AudiobookProgressRecorder {
    fun record(
        bookId: String,
        chapterIndex: Int,
        seconds: Int,
        addSeconds: Long,
        reachedEnd: Boolean,
        event: ProgressEvent,
        modality: ActivityModality,
    )
}

private class AndroidMediaPlayerBackend(private val mp: MediaPlayer) : AudiobookPlayerBackend {
    override val isPlaying: Boolean get() = mp.isPlaying
    override val currentPositionMs: Long get() = mp.currentPosition.toLong().coerceAtLeast(0L)
    override val durationMs: Long get() = mp.duration.toLong().coerceAtLeast(0L)

    override fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mp.seekTo(clamped.toLong(), MediaPlayer.SEEK_CLOSEST)
        } else {
            mp.seekTo(clamped)
        }
    }

    override fun setSpeed(speed: Float) {
        val params = mp.playbackParams
        if (params.speed != speed) {
            params.speed = speed
            mp.playbackParams = params
        }
    }

    override fun start() {
        mp.start()
    }

    override fun pause() {
        mp.pause()
    }

    override fun stop() {
        mp.stop()
    }

    override fun release() {
        mp.release()
    }

    override fun setOnCompletionListener(listener: () -> Unit) {
        mp.setOnCompletionListener { listener() }
    }

    override fun setOnErrorListener(listener: (what: Int, extra: Int) -> Boolean) {
        mp.setOnErrorListener { _, what, extra -> listener(what, extra) }
    }
}

private object AndroidAudiobookPlayerFactory : AudiobookPlayerFactory {
    override fun createPrepared(bookFile: File, track: AudiobookTrack): AudiobookPlayerBackend {
        val span = LocalAudiobookImporter.findStoredZipEntrySpan(bookFile, track.zipEntryPath)
            ?: throw IllegalStateException("Unable to locate audio stream '${track.zipEntryPath}' inside audiobook.")
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            FileInputStream(bookFile).use { fis ->
                mp.setDataSource(fis.fd, span.offset, span.length)
            }
            mp.prepare()
            return AndroidMediaPlayerBackend(mp)
        } catch (e: Exception) {
            try { mp.release() } catch (_: Exception) {}
            throw e
        }
    }
}

private class AndroidAudiobookScheduler : AudiobookScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun post(action: Runnable) {
        handler.post(action)
    }

    override fun postDelayed(action: Runnable, delayMs: Long) {
        handler.postDelayed(action, delayMs)
    }

    override fun removeCallbacks(action: Runnable) {
        handler.removeCallbacks(action)
    }
}

private class AndroidAudiobookServiceBridge(private val appCtx: Context) : AudiobookServiceBridge {
    @Volatile
    private var boundController: LocalAudiobookPlaybackController? = null
    @Volatile
    private var boundOwnershipGen: Long = 0L

    override fun bind(
        controller: LocalAudiobookPlaybackController,
        onSkipNext: () -> Unit,
        onSkipPrev: () -> Unit,
        onSeekFraction: (Float) -> Unit,
    ) {
        val ownershipGen = ReaderAudioService.claimOwnership(
            controller = controller,
            notificationTargetActivity = com.holos.reader.ui.LocalAudiobookActivity::class.java,
            onSkipNext = onSkipNext,
            onSkipPrev = onSkipPrev,
            onSeekFraction = onSeekFraction,
            onRetire = { controller.retireAsSuperseded() },
        )
        boundController = controller
        boundOwnershipGen = ownershipGen
    }

    override fun start(
        title: String,
        subtitle: String,
        bookId: String,
        album: String,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
        sessionGen: Long,
    ) {
        ReaderAudioService.start(
            context = appCtx,
            title = title,
            subtitle = subtitle,
            bookId = bookId,
            album = album,
            positionMs = positionMs,
            durationMs = durationMs,
            speed = speed,
            sessionGen = sessionGen,
            ownershipGen = boundOwnershipGen,
        )
    }

    override fun refresh(
        title: String,
        subtitle: String,
        album: String,
        positionMs: Long,
        durationMs: Long,
        speed: Float,
    ) {
        ReaderAudioService.refresh(
            context = appCtx,
            title = title,
            subtitle = subtitle,
            album = album,
            positionMs = positionMs,
            durationMs = durationMs,
            speed = speed,
            owner = boundController,
            ownershipGen = boundOwnershipGen,
        )
    }

    override fun requestResume() {
        ReaderAudioService.requestResume(appCtx)
    }

    override fun releaseIfOwner(controller: LocalAudiobookPlaybackController, stopService: Boolean) {
        val expectedGen = boundOwnershipGen.takeIf { boundController === controller && it > 0L }
        if (stopService && ReaderAudioService.releaseOwnershipIfOwner(controller, expectedGen)) {
            boundOwnershipGen = 0L
            ReaderAudioService.stop(appCtx)
        }
    }
}

/**
 * Pure Android `MediaPlayer` playback controller for local authored audiobooks (#214).
 *
 * Strictly independent of TTS engines (`HolosEngineHolder`, `TtsPlaybackController`, `OfflineAudioCache`):
 * - Plays directly from `STORED` tracks inside the packaged library file via `(fd, offset, length)`
 * - Supports chapter seeking, speed control (0.5x..2.5x), sleep timer, background playback,
 *   `MediaSession` / notification controls, manifest-gap skipping, and offline cold resume
 */
class LocalAudiobookPlaybackController internal constructor(
    private val bookId: String,
    private val bookFile: File,
    initialManifest: AudiobookManifest,
    private val statePersistence: AudiobookStatePersistence,
    private val progressRecorder: AudiobookProgressRecorder,
    private val playerFactory: AudiobookPlayerFactory,
    private val scheduler: AudiobookScheduler,
    private val serviceBridge: AudiobookServiceBridge,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val trackingEnabledProvider: () -> Boolean = { true },
    private val fallbackProgressProvider: () -> AudiobookFallbackProgress? = { null },
) : MediaPlaybackController {

    constructor(
        context: Context,
        bookId: String,
        bookFile: File,
        initialManifest: AudiobookManifest,
        stateStore: LocalAudiobookStateStore = LocalAudiobookStateStore(context),
        db: BookDatabase = BookDatabase(context),
    ) : this(
        bookId = bookId,
        bookFile = bookFile,
        initialManifest = initialManifest,
        statePersistence = object : AudiobookStatePersistence {
            override fun load(bookId: String): AudiobookPlaybackState? = stateStore.load(bookId)
            override fun save(state: AudiobookPlaybackState, syncCommit: Boolean) =
                stateStore.save(state, syncCommit = syncCommit)
        },
        progressRecorder = AudiobookProgressRecorder { id, ch, sec, addSec, reachedEnd, event, modality ->
            db.updateProgress(
                bookId = id,
                chapterIndex = ch,
                blockIndex = sec,
                addSeconds = addSec,
                reachedEnd = reachedEnd,
                event = event,
                modality = modality,
            )
        },
        playerFactory = AndroidAudiobookPlayerFactory,
        scheduler = AndroidAudiobookScheduler(),
        serviceBridge = AndroidAudiobookServiceBridge(context.applicationContext),
        trackingEnabledProvider = {
            try {
                ReaderPreferences(context.applicationContext).readingTimeTrackingEnabled
            } catch (_: Throwable) {
                true
            }
        },
        fallbackProgressProvider = {
            runCatching {
                db.getBook(bookId)?.let { rec ->
                    AudiobookFallbackProgress(
                        chapterIndex = rec.lastChapterIndex,
                        globalSeconds = rec.lastBlockIndex,
                        completed = rec.status == com.holos.reader.epub.ReadingStatus.FINISHED,
                    )
                }
            }.getOrNull()
        },
    )

    interface Listener {
        fun onStateChanged(snapshot: Snapshot)
        fun onWarning(message: String)
        fun onError(message: String)
    }

    data class Snapshot(
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val globalPositionMs: Long,
        val totalDurationMs: Long,
        val chapterIndex: Int,
        val chapterTitle: String,
        val trackIndex: Int,
        val playbackSpeed: Float,
        val sleepRemainingMs: Long,
        val sleepEndOfChapter: Boolean,
        val trackLocalMs: Long = 0L,
        val manifestRevision: Long = 0L,
    )

    private val lock = Any()

    @Volatile
    var manifest: AudiobookManifest = initialManifest
        private set

    private var player: AudiobookPlayerBackend? = null
    private var preparedTrackIndex: Int = -1
    private var isPrepared: Boolean = false
    private var hasAudioFocus: Boolean = false
    private var awaitingFocusGeneration: Long = 0L
    private var commandSeq: Long = 0L
    private val playingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)
    private val sessionTracker = ReadingSessionTracker(clockMs = elapsedRealtimeMs)
    private var pendingTrackingSeconds: Long = 0L

    @Volatile
    private var currentTrackIndex: Int = 0
    @Volatile
    private var currentTrackLocalMs: Long = 0L
    @Volatile
    private var currentGlobalPositionMs: Long = 0L
    @Volatile
    private var currentChapterIndex: Int = 0
    @Volatile
    private var currentSpeed: Float = 1.0f

    @Volatile
    private var sleepDeadlineElapsedMs: Long = 0L
    @Volatile
    private var sleepEndOfChapter: Boolean = false
    @Volatile
    private var sleepAnchorChapterIndex: Int = -1
    @Volatile
    private var lastPersistedMs: Long = -1L
    @Volatile
    private var completedAtEnd: Boolean = false
    @Volatile
    private var manifestRevision: Long = 0L

    @Volatile
    var listener: Listener? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!playingFlag.get() || pausedFlag.get()) return
            pollPlaybackProgress()
            if (playingFlag.get() && !pausedFlag.get()) {
                scheduler.postDelayed(this, 400L)
            }
        }
    }

    override val isPlaying: Boolean get() = playingFlag.get()
    override val isPaused: Boolean get() = pausedFlag.get()

    fun getCurrentSpeed(): Float = currentSpeed
    fun getCurrentGlobalPositionMs(): Long {
        synchronized(lock) {
            val mp = player
            if (mp != null && isPrepared && playingFlag.get() && !pausedFlag.get()) {
                try {
                    val localMs = mp.currentPositionMs.coerceAtLeast(0L)
                    currentTrackLocalMs = localMs
                    currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                } catch (_: Exception) {}
            }
        }
        return currentGlobalPositionMs
    }
    fun getCurrentChapterIndex(): Int = currentChapterIndex

    fun restoreSavedState(): AudiobookPlaybackState {
        val saved = statePersistence.load(bookId)
        if (saved != null) {
            completedAtEnd = saved.completed
            currentSpeed = saved.playbackSpeed.coerceIn(LocalAudiobookStateStore.MIN_SPEED, LocalAudiobookStateStore.MAX_SPEED)
            val useTrackAnchor = saved.trackIndex in manifest.tracks.indices &&
                (saved.trackLocalMs >= 0L || manifest.tracks[saved.trackIndex].durationMs <= 0L)
            val savedTrack = manifest.tracks.getOrNull(saved.trackIndex)
            val preserveUnclampedLocal = useTrackAnchor &&
                savedTrack != null &&
                !savedTrack.missing &&
                saved.trackLocalMs > savedTrack.durationMs &&
                savedTrack.durationMs > 0L
            if (preserveUnclampedLocal) {
                val starts = AudiobookTimeline.trackGlobalStarts(manifest.tracks)
                val localMs = saved.trackLocalMs.coerceAtLeast(0L)
                val globalPos = starts[saved.trackIndex] + localMs
                currentTrackIndex = saved.trackIndex
                currentTrackLocalMs = localMs
                currentGlobalPositionMs = globalPos
                currentChapterIndex = saved.chapterIndex
                    .takeIf { it in manifest.chapters.indices && manifest.chapters[it].trackIndex == saved.trackIndex }
                    ?: AudiobookTimeline.chapterIndexAtPosition(manifest.chapters, saved.trackIndex, localMs, globalPos)
            } else {
                val resolved = if (useTrackAnchor) {
                    AudiobookTimeline.resolveTrackTarget(
                        manifest = manifest,
                        trackIndex = saved.trackIndex,
                        trackLocalMs = saved.trackLocalMs.coerceAtLeast(0L),
                        chapterIndexHint = saved.chapterIndex,
                    )
                } else {
                    AudiobookTimeline.resolveTarget(manifest, saved.globalPositionMs)
                }
                if (resolved != null) {
                    currentTrackIndex = resolved.trackIndex
                    currentTrackLocalMs = resolved.trackLocalMs
                    currentGlobalPositionMs = resolved.globalPositionMs
                    currentChapterIndex = resolved.chapterIndex
                }
            }
        } else {
            val fb = fallbackProgressProvider()?.takeIf {
                it.globalSeconds > 0 || it.chapterIndex > 0 || it.completed
            }
            var recovered = false
            if (fb != null) {
                val chapterHint = fb.chapterIndex.takeIf { it in manifest.chapters.indices }
                val targetChapter = chapterHint?.let { manifest.chapters[it] }
                val precedingKnown = if (targetChapter != null) {
                    (0 until targetChapter.trackIndex).all { idx ->
                        val t = manifest.tracks.getOrNull(idx)
                        t != null && (t.missing || t.durationMs > 0L)
                    }
                } else {
                    manifest.tracks.all { it.missing || it.durationMs > 0L }
                }
                val resolved = when {
                    fb.globalSeconds > 0 && precedingKnown -> {
                        AudiobookTimeline.resolveTarget(manifest, fb.globalSeconds.toLong() * 1000L)
                    }
                    targetChapter != null -> {
                        AudiobookTimeline.resolveTrackTarget(
                            manifest = manifest,
                            trackIndex = targetChapter.trackIndex,
                            trackLocalMs = targetChapter.startMs.coerceAtLeast(0L),
                            chapterIndexHint = chapterHint,
                        )
                    }
                    else -> null
                }
                if (resolved != null) {
                    currentTrackIndex = resolved.trackIndex
                    currentTrackLocalMs = resolved.trackLocalMs
                    currentGlobalPositionMs = resolved.globalPositionMs
                    currentChapterIndex = resolved.chapterIndex
                    completedAtEnd = fb.completed
                    currentSpeed = 1.0f
                    recovered = true
                }
            }
            if (!recovered) {
                val firstPlayable = manifest.tracks.indexOfFirst { !it.missing }.coerceAtLeast(0)
                currentTrackIndex = firstPlayable
                currentTrackLocalMs = 0L
                val starts = AudiobookTimeline.trackGlobalStarts(manifest.tracks)
                currentGlobalPositionMs = starts.getOrElse(firstPlayable) { 0L }
                currentChapterIndex = AudiobookTimeline.chapterIndexAtPosition(
                    manifest.chapters,
                    firstPlayable,
                    0L,
                    currentGlobalPositionMs,
                )
                completedAtEnd = false
                currentSpeed = 1.0f
            }
        }
        notifyListener()
        return currentState()
    }

    fun currentState(): AudiobookPlaybackState = AudiobookPlaybackState(
        bookId = bookId,
        globalPositionMs = currentGlobalPositionMs,
        chapterIndex = currentChapterIndex,
        trackIndex = currentTrackIndex,
        playbackSpeed = currentSpeed,
        updatedAtMs = wallClockMs(),
        trackLocalMs = currentTrackLocalMs,
        completed = completedAtEnd,
    )

    fun startOrResume() {
        if (playingFlag.get() && !pausedFlag.get()) return
        if (completedAtEnd) {
            val restartTarget = AudiobookTimeline.firstPlayableTrackTarget(manifest)
            if (restartTarget == null) {
                listener?.onError("No playable audio tracks in audiobook.")
                return
            }
            if (restartTarget.skippedMissingTrack) {
                listener?.onWarning("Skipped missing track in audiobook manifest.")
            }
            completedAtEnd = false
            startAtTarget(restartTarget, requestService = true)
            return
        }
        if (playingFlag.get() && pausedFlag.get()) {
            serviceBridge.requestResume()
            return
        }
        val target = AudiobookTimeline.resolveTrackTarget(
            manifest = manifest,
            trackIndex = currentTrackIndex,
            trackLocalMs = currentTrackLocalMs,
            chapterIndexHint = currentChapterIndex,
        ) ?: AudiobookTimeline.resolveTarget(manifest, currentGlobalPositionMs)
        if (target == null) {
            listener?.onError("No playable audio tracks in audiobook.")
            return
        }
        if (target.skippedMissingTrack) {
            listener?.onWarning("Skipped missing track in audiobook manifest.")
        }
        startAtTarget(target, requestService = true)
    }

    fun seekToChapter(chapterIndex: Int, autoPlay: Boolean = false) {
        val ch = manifest.chapters.getOrNull(chapterIndex) ?: return
        if (ch.missingTrack) {
            listener?.onWarning("Chapter '${ch.title}' references a missing track; advancing to next playable track.")
        }
        val resolved = AudiobookTimeline.resolveChapterTarget(manifest, chapterIndex) ?: return
        seekToResolvedTarget(resolved, autoPlay = autoPlay, warnIfSkipped = !ch.missingTrack)
    }

    fun seekToBookmark(locator: AudiobookBookmarkLocator, autoPlay: Boolean = false) {
        val useTrackAnchor = locator.trackIndex in manifest.tracks.indices &&
            (locator.trackLocalMs >= 0L || manifest.tracks[locator.trackIndex].durationMs <= 0L)
        val resolved = if (useTrackAnchor) {
            AudiobookTimeline.resolveTrackTarget(
                manifest = manifest,
                trackIndex = locator.trackIndex,
                trackLocalMs = locator.trackLocalMs.coerceAtLeast(0L),
                chapterIndexHint = locator.chapterIndex,
            )
        } else {
            AudiobookTimeline.resolveTarget(manifest, locator.positionMs)
        } ?: return
        seekToResolvedTarget(resolved, autoPlay = autoPlay, warnIfSkipped = true)
    }

    fun applyProbedManifest(probed: AudiobookManifest) {
        var changed = false
        synchronized(lock) {
            if (probed.tracks.size != manifest.tracks.size) return
            val mergedTracks = manifest.tracks.mapIndexed { idx, cur ->
                val candidate = probed.tracks[idx]
                val bestDur = maxOf(cur.durationMs, candidate.durationMs)
                if (bestDur != cur.durationMs) {
                    changed = true
                    cur.copy(durationMs = bestDur)
                } else {
                    cur
                }
            }
            if (!changed) return
            val starts = AudiobookTimeline.trackGlobalStarts(mergedTracks)
            val total = mergedTracks.sumOf { it.durationMs.coerceAtLeast(0L) }
            val updatedChapters = manifest.chapters.map { ch ->
                val t = mergedTracks.getOrNull(ch.trackIndex)
                val tStart = starts.getOrElse(ch.trackIndex) { 0L }
                val endLocal = if (ch.endMs > ch.startMs) ch.endMs else (t?.durationMs ?: ch.startMs)
                ch.copy(endMs = endLocal, globalStartMs = tStart + ch.startMs, globalEndMs = tStart + endLocal)
            }
            manifest = manifest.copy(
                totalDurationMs = maxOf(manifest.totalDurationMs, total),
                tracks = mergedTracks,
                chapters = updatedChapters,
            )
            manifestRevision++
            currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, currentTrackLocalMs)
            currentChapterIndex = AudiobookTimeline.chapterIndexAtPosition(
                manifest.chapters,
                currentTrackIndex,
                currentTrackLocalMs,
                currentGlobalPositionMs,
            )
        }
        refreshMediaService()
        notifyListener()
    }

    fun nextChapter() {
        val resolved = AudiobookTimeline.resolveDirectionalChapterTarget(
            manifest = manifest,
            currentChapterIndex = currentChapterIndex,
            direction = +1,
        ) ?: return
        seekToResolvedTarget(resolved, autoPlay = playingFlag.get() && !pausedFlag.get(), warnIfSkipped = true)
    }

    fun prevChapter() {
        val curCh = manifest.chapters.getOrNull(currentChapterIndex)
        val withinChapterMs = if (curCh != null) currentGlobalPositionMs - curCh.globalStartMs else 0L
        val shouldPlay = playingFlag.get() && !pausedFlag.get()
        if (withinChapterMs > 3_000L || currentChapterIndex == 0) {
            val curTrack = curCh?.let { manifest.tracks.getOrNull(it.trackIndex) }
            if (curCh != null && !curCh.missingTrack && curTrack != null && !curTrack.missing) {
                seekToChapter(currentChapterIndex, autoPlay = shouldPlay)
                return
            }
        }
        val prevResolved = AudiobookTimeline.resolveDirectionalChapterTarget(
            manifest = manifest,
            currentChapterIndex = currentChapterIndex,
            direction = -1,
        )
        if (prevResolved != null) {
            seekToResolvedTarget(prevResolved, autoPlay = shouldPlay, warnIfSkipped = true)
        } else if (curCh != null && !curCh.missingTrack) {
            seekToChapter(currentChapterIndex, autoPlay = shouldPlay)
        }
    }

    fun skipRelativeMs(deltaMs: Long) {
        val resolved = AudiobookTimeline.resolveRelativeSeekTarget(
            manifest = manifest,
            currentTrackIndex = currentTrackIndex,
            currentTrackLocalMs = currentTrackLocalMs,
            deltaMs = deltaMs,
        ) ?: return
        seekToResolvedTarget(resolved, autoPlay = false, warnIfSkipped = true)
    }

    fun seekToGlobalMs(targetGlobalMs: Long, autoPlay: Boolean = false) {
        val resolved = AudiobookTimeline.resolveTarget(manifest, targetGlobalMs) ?: return
        seekToResolvedTarget(resolved, autoPlay = autoPlay, warnIfSkipped = true)
    }

    private fun seekToResolvedTarget(
        resolved: ResolvedPlaybackTarget,
        autoPlay: Boolean,
        warnIfSkipped: Boolean,
    ) {
        if (warnIfSkipped && resolved.skippedMissingTrack) {
            listener?.onWarning("Skipped missing track in audiobook manifest.")
        }
        val wasActivelyPlaying = playingFlag.get() && !pausedFlag.get()
        val shouldPlay = autoPlay || wasActivelyPlaying

        synchronized(lock) {
            completedAtEnd = false
            commandSeq++
            currentTrackIndex = resolved.trackIndex
            currentTrackLocalMs = resolved.trackLocalMs
            currentGlobalPositionMs = resolved.globalPositionMs
            currentChapterIndex = resolved.chapterIndex

            val mp = player
            if (isPrepared && preparedTrackIndex == resolved.trackIndex && mp != null) {
                seekMediaPlayer(mp, resolved.trackLocalMs)
                bindPlayerCallbacksLocked(mp, commandSeq)
                if (shouldPlay && !mp.isPlaying) {
                    if (hasAudioFocus) {
                        applySpeedLocked(mp)
                        mp.start()
                        playingFlag.set(true)
                        pausedFlag.set(false)
                        syncTrackingAndAudioStateLocked(true)
                        scheduleTick()
                    } else {
                        playingFlag.set(true)
                        pausedFlag.set(false)
                        syncTrackingAndAudioStateLocked(false)
                        requestForegroundAndFocusLocked()
                    }
                }
            } else if (shouldPlay) {
                startAtTargetLocked(resolved, requestService = !hasAudioFocus || !playingFlag.get())
            } else {
                // Prepare lazily or update position cleanly while paused/stopped
                if (isPrepared && preparedTrackIndex != resolved.trackIndex) {
                    releasePlayerLocked()
                }
            }
        }
        persistState(syncCommit = true, event = ProgressEvent.NAVIGATION, reachedEnd = false, flushTime = false)
        refreshMediaService()
        notifyListener()
    }

    fun setSpeed(speed: Float) {
        synchronized(lock) {
            currentSpeed = speed.coerceIn(LocalAudiobookStateStore.MIN_SPEED, LocalAudiobookStateStore.MAX_SPEED)
            val mp = player
            // Nonzero playbackParams starts a prepared MediaPlayer. While paused or awaiting focus,
            // only save the request; onAudioFocusGranted/resumeIfPaused applies it after focus is granted.
            if (mp != null && isPrepared && hasAudioFocus && playingFlag.get() && !pausedFlag.get() && mp.isPlaying) {
                applySpeedLocked(mp)
            }
        }
        persistState(syncCommit = true)
        refreshMediaService()
        notifyListener()
    }

    fun setSleepTimerMinutes(minutes: Int) {
        sleepEndOfChapter = false
        sleepAnchorChapterIndex = -1
        sleepDeadlineElapsedMs = if (minutes > 0) {
            elapsedRealtimeMs() + minutes.toLong() * 60_000L
        } else {
            0L
        }
        notifyListener()
    }

    fun setSleepEndOfChapter() {
        sleepDeadlineElapsedMs = 0L
        sleepEndOfChapter = true
        sleepAnchorChapterIndex = currentChapterIndex
        notifyListener()
    }

    fun clearSleepTimer() {
        sleepDeadlineElapsedMs = 0L
        sleepEndOfChapter = false
        sleepAnchorChapterIndex = -1
        notifyListener()
    }

    override fun pauseIfPlaying(immediate: Boolean) {
        synchronized(lock) {
            commandSeq++
            sessionCounter.incrementAndGet()
            hasAudioFocus = false
            awaitingFocusGeneration = 0L
            val mp = player
            if (mp != null && isPrepared) {
                try {
                    if (mp.isPlaying) {
                        val localMs = mp.currentPositionMs.coerceAtLeast(0L)
                        currentTrackLocalMs = localMs
                        currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                        currentChapterIndex = AudiobookTimeline.chapterIndexAtPosition(
                            manifest.chapters,
                            currentTrackIndex,
                            localMs,
                            currentGlobalPositionMs,
                        )
                        mp.pause()
                    }
                } catch (e: Exception) {
                    logWarn("pauseIfPlaying failed", e)
                }
            }
            if (playingFlag.get()) pausedFlag.set(true)
            syncTrackingAndAudioStateLocked(false)
        }
        scheduler.removeCallbacks(tickRunnable)
        persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
        refreshMediaService()
        notifyListener()
    }

    override fun resumeIfPaused(): Boolean {
        var failureMessage: String? = null
        val resumed = synchronized(lock) {
            if (!playingFlag.get() || !pausedFlag.get()) return@synchronized false
            if (sleepDeadlineElapsedMs > 0L && elapsedRealtimeMs() >= sleepDeadlineElapsedMs) {
                sleepDeadlineElapsedMs = 0L
            }
            val mp = player
            if (mp != null && isPrepared) {
                hasAudioFocus = true
                awaitingFocusGeneration = 0L
                try {
                    commandSeq++
                    bindPlayerCallbacksLocked(mp, commandSeq)
                    applySpeedLocked(mp)
                    mp.start()
                    pausedFlag.set(false)
                    syncTrackingAndAudioStateLocked(true)
                    true
                } catch (e: Exception) {
                    hasAudioFocus = false
                    syncTrackingAndAudioStateLocked(false)
                    logWarn("resumeIfPaused failed", e)
                    false
                }
            } else {
                val target = if (completedAtEnd) {
                    AudiobookTimeline.firstPlayableTrackTarget(manifest)
                } else {
                    AudiobookTimeline.resolveTrackTarget(
                        manifest = manifest,
                        trackIndex = currentTrackIndex,
                        trackLocalMs = currentTrackLocalMs,
                        chapterIndexHint = currentChapterIndex,
                    ) ?: AudiobookTimeline.resolveTarget(manifest, currentGlobalPositionMs)
                } ?: return@synchronized false
                if (completedAtEnd) completedAtEnd = false
                failureMessage = startAtTargetLocked(target, requestService = false)
                failureMessage == null
            }
        }
        if (failureMessage != null) {
            completeStartFailure(failureMessage!!)
            return false
        }
        if (resumed) {
            scheduleTick()
            refreshMediaService()
            notifyListener()
        }
        return resumed
    }

    override fun togglePause(immediate: Boolean): Boolean {
        return if (!playingFlag.get()) {
            startOrResume()
            true
        } else if (pausedFlag.get()) {
            serviceBridge.requestResume()
            true
        } else {
            pauseIfPlaying(immediate)
            false
        }
    }

    override fun stop() {
        synchronized(lock) {
            commandSeq++
            sessionCounter.incrementAndGet()
            hasAudioFocus = false
            awaitingFocusGeneration = 0L
            val mp = player
            // An asynchronous seek while paused may not have reached the decoder yet.
            if (mp != null && isPrepared && !pausedFlag.get()) {
                try {
                    val localMs = mp.currentPositionMs.coerceAtLeast(0L)
                    currentTrackLocalMs = localMs
                    currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                    currentChapterIndex = AudiobookTimeline.chapterIndexAtPosition(
                        manifest.chapters,
                        currentTrackIndex,
                        localMs,
                        currentGlobalPositionMs,
                    )
                } catch (_: Exception) {}
            }
            releasePlayerLocked()
            playingFlag.set(false)
            pausedFlag.set(false)
            syncTrackingAndAudioStateLocked(false)
        }
        scheduler.removeCallbacks(tickRunnable)
        persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
        notifyListener()
    }

    override fun onAudioFocusGranted(generation: Long) {
        var failureMessage: String? = null
        val started = synchronized(lock) {
            if (generation <= 0L || generation != sessionCounter.get() || generation != awaitingFocusGeneration) {
                return@synchronized false
            }
            val mp = player
            if (mp == null || !isPrepared || !playingFlag.get() || pausedFlag.get()) {
                awaitingFocusGeneration = 0L
                return@synchronized false
            }
            val activeSeq = commandSeq
            awaitingFocusGeneration = 0L
            hasAudioFocus = true
            try {
                if (!mp.isPlaying) {
                    applySpeedLocked(mp)
                    mp.start()
                }
                syncTrackingAndAudioStateLocked(true)
                true
            } catch (e: Exception) {
                val msg = "Unable to play audio track: ${e.message}"
                if (failAttemptLocked(
                        expectedSeq = activeSeq,
                        expectedGeneration = generation,
                        failedPlayer = mp,
                        logLabel = "start on focus grant failed",
                        error = e,
                    )
                ) {
                    failureMessage = msg
                }
                false
            }
        }
        if (failureMessage != null) {
            completeStartFailure(failureMessage!!)
        } else if (started) {
            scheduleTick()
            refreshMediaService()
            notifyListener()
        }
    }

    override fun onAudioFocusDenied(generation: Long) {
        val matches = synchronized(lock) {
            generation > 0L && generation == sessionCounter.get() && generation == awaitingFocusGeneration
        }
        if (!matches) return
        pauseIfPlaying(immediate = true)
    }

    fun detachListener(expected: Listener) {
        synchronized(lock) {
            if (listener === expected) {
                listener = null
            }
        }
    }

    /**
     * Retires this controller when another controller takes ownership of playback/service:
     * stops and releases the active player, invalidates pending callbacks/focus tokens,
     * detaches UI callbacks, and persists state without stopping the foreground service.
     */
    fun retireAsSuperseded() {
        synchronized(lock) {
            commandSeq++
            sessionCounter.incrementAndGet()
            hasAudioFocus = false
            awaitingFocusGeneration = 0L
            val mp = player
            if (mp != null && isPrepared && !pausedFlag.get()) {
                try {
                    val localMs = mp.currentPositionMs.coerceAtLeast(0L)
                    currentTrackLocalMs = localMs
                    currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                    currentChapterIndex = AudiobookTimeline.chapterIndexAtPosition(
                        manifest.chapters,
                        currentTrackIndex,
                        localMs,
                        currentGlobalPositionMs,
                    )
                } catch (_: Exception) {}
            }
            releasePlayerLocked()
            playingFlag.set(false)
            pausedFlag.set(false)
            syncTrackingAndAudioStateLocked(false)
            listener = null
        }
        clearRetainedIfSame(this)
        scheduler.removeCallbacks(tickRunnable)
        persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
    }

    fun release(stopService: Boolean) {
        synchronized(lock) {
            listener = null
        }
        clearRetainedIfSame(this)
        stop()
        serviceBridge.releaseIfOwner(this, stopService)
    }

    fun bindToMediaService() {
        serviceBridge.bind(
            controller = this,
            onSkipNext = { scheduler.post { nextChapter() } },
            onSkipPrev = { scheduler.post { prevChapter() } },
            onSeekFraction = { frac ->
                scheduler.post {
                    val total = effectiveTotalDurationMs()
                    if (total > 0L) seekToGlobalMs((total * frac.coerceIn(0f, 1f)).toLong())
                }
            },
        )
    }

    private fun startAtTarget(target: ResolvedPlaybackTarget, requestService: Boolean) {
        val failureMessage = synchronized(lock) {
            startAtTargetLocked(target, requestService)
        }
        if (failureMessage != null) {
            completeStartFailure(failureMessage)
        } else {
            notifyListener()
        }
    }

    internal fun handleSyncStartFailure(
        expectedSeq: Long,
        expectedGeneration: Long?,
        failedPlayer: AudiobookPlayerBackend?,
        message: String,
        error: Throwable? = null,
    ): Boolean {
        val handled = synchronized(lock) {
            failAttemptLocked(
                expectedSeq = expectedSeq,
                expectedGeneration = expectedGeneration,
                failedPlayer = failedPlayer,
                logLabel = message,
                error = error,
            )
        }
        if (handled) {
            completeStartFailure(message)
        }
        return handled
    }

    private fun failAttemptLocked(
        expectedSeq: Long,
        expectedGeneration: Long?,
        failedPlayer: AudiobookPlayerBackend?,
        logLabel: String,
        error: Throwable?,
    ): Boolean {
        if (commandSeq != expectedSeq) {
            if (failedPlayer != null && failedPlayer !== player) {
                detachAndReleaseBackend(failedPlayer)
            }
            return false
        }
        if (expectedGeneration != null && sessionCounter.get() != expectedGeneration) {
            if (failedPlayer != null && failedPlayer !== player) {
                detachAndReleaseBackend(failedPlayer)
            }
            return false
        }
        if (failedPlayer != null && player != null && player !== failedPlayer) {
            detachAndReleaseBackend(failedPlayer)
            return false
        }
        logError(logLabel, error)
        commandSeq++
        sessionCounter.incrementAndGet()
        awaitingFocusGeneration = 0L
        hasAudioFocus = false
        val releasedPlayer = player
        releasePlayerLocked()
        if (failedPlayer != null && failedPlayer !== releasedPlayer) {
            detachAndReleaseBackend(failedPlayer)
        }
        playingFlag.set(false)
        pausedFlag.set(false)
        syncTrackingAndAudioStateLocked(false)
        return true
    }

    private fun completeStartFailure(message: String) {
        scheduler.removeCallbacks(tickRunnable)
        serviceBridge.releaseIfOwner(this, stopService = true)
        persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
        listener?.onError(message)
        notifyListener()
    }

    private fun bindPlayerCallbacksLocked(mp: AudiobookPlayerBackend, expectedSeq: Long) {
        mp.setOnCompletionListener {
            scheduler.post { onTrackCompleted(mp, expectedSeq) }
        }
        mp.setOnErrorListener { what, extra ->
            logWarn("MediaPlayer error what=$what extra=$extra")
            scheduler.post { onPlayerError(mp, expectedSeq, what, extra) }
            true
        }
    }

    private fun startAtTargetLocked(target: ResolvedPlaybackTarget, requestService: Boolean): String? {
        val track = manifest.tracks.getOrNull(target.trackIndex)
        if (track == null || track.missing) {
            listener?.onError("Track ${target.trackIndex} is unavailable.")
            return null
        }

        releasePlayerLocked()
        // Record the intended retry target before backend allocation so a failed transition
        // never leaves Play pointing at the tail of the previous track.
        currentTrackIndex = target.trackIndex
        currentTrackLocalMs = target.trackLocalMs
        currentGlobalPositionMs = target.globalPositionMs
        currentChapterIndex = target.chapterIndex
        commandSeq++
        val activeSeq = commandSeq

        var mp: AudiobookPlayerBackend? = null
        return try {
            mp = playerFactory.createPrepared(bookFile, track)
            val measuredDur = mp.durationMs.coerceAtLeast(0L)
            if (measuredDur > 0L && (track.durationMs <= 0L || measuredDur > track.durationMs)) {
                updateTrackDurationInManifest(target.trackIndex, measuredDur)
            }

            player = mp
            preparedTrackIndex = target.trackIndex
            isPrepared = true

            if (target.trackLocalMs > 0L) seekMediaPlayer(mp, target.trackLocalMs)
            bindPlayerCallbacksLocked(mp, activeSeq)

            playingFlag.set(true)
            pausedFlag.set(false)

            val needFocus = requestService || !hasAudioFocus
            if (needFocus) {
                // Defer playbackParams/speed and start() until foreground promotion + audio focus grant.
                syncTrackingAndAudioStateLocked(false)
                requestForegroundAndFocusLocked()
            } else {
                awaitingFocusGeneration = 0L
                applySpeedLocked(mp)
                mp.start()
                syncTrackingAndAudioStateLocked(true)
                scheduleTick()
                bindToMediaService()
                refreshMediaService()
            }
            persistState(syncCommit = false, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
            null
        } catch (e: Exception) {
            val msg = "Unable to play audio track: ${e.message}"
            if (failAttemptLocked(
                    expectedSeq = activeSeq,
                    expectedGeneration = null,
                    failedPlayer = mp,
                    logLabel = "Failed to prepare/start MediaPlayer for track ${track.index}",
                    error = e,
                )
            ) {
                msg
            } else {
                null
            }
        }
    }

    private fun requestForegroundAndFocusLocked() {
        hasAudioFocus = false
        bindToMediaService()
        val gen = sessionCounter.incrementAndGet()
        awaitingFocusGeneration = gen
        serviceBridge.start(
            title = manifest.title,
            subtitle = currentChapterTitle(),
            bookId = bookId,
            album = manifest.author,
            positionMs = currentGlobalPositionMs,
            durationMs = effectiveTotalDurationMs(),
            speed = currentSpeed,
            sessionGen = gen,
        )
    }

    private fun onTrackCompleted(originPlayer: AudiobookPlayerBackend, expectedSeq: Long) {
        val nextTrack: Int?
        val skippedGap: Boolean
        val target: ResolvedPlaybackTarget?
        var stoppedForSleep = false
        synchronized(lock) {
            if (player !== originPlayer || !isPrepared || !playingFlag.get() || pausedFlag.get() || commandSeq != expectedSeq) {
                return
            }
            commandSeq++
            nextTrack = AudiobookTimeline.nextPlayableTrackIndex(manifest.tracks, currentTrackIndex)
            if (nextTrack != null) {
                skippedGap = nextTrack > currentTrackIndex + 1
                val starts = AudiobookTimeline.trackGlobalStarts(manifest.tracks)
                val nextGlobal = starts[nextTrack]
                val candidate = ResolvedPlaybackTarget(
                    trackIndex = nextTrack,
                    trackLocalMs = 0L,
                    globalPositionMs = nextGlobal,
                    chapterIndex = AudiobookTimeline.chapterIndexAtPosition(manifest.chapters, nextTrack, 0L, nextGlobal),
                    skippedMissingTrack = skippedGap,
                )
                val sleepBoundaryHit =
                    (sleepEndOfChapter && sleepAnchorChapterIndex >= 0 && !isSameChapterBoundary(candidate.chapterIndex, sleepAnchorChapterIndex)) ||
                        (sleepDeadlineElapsedMs > 0L && elapsedRealtimeMs() >= sleepDeadlineElapsedMs)
                if (sleepBoundaryHit) {
                    stoppedForSleep = true
                    target = null
                    releasePlayerLocked()
                    currentTrackIndex = candidate.trackIndex
                    currentTrackLocalMs = candidate.trackLocalMs
                    currentGlobalPositionMs = candidate.globalPositionMs
                    currentChapterIndex = candidate.chapterIndex
                    hasAudioFocus = false
                    awaitingFocusGeneration = 0L
                    sessionCounter.incrementAndGet()
                    playingFlag.set(true)
                    pausedFlag.set(true)
                    sleepDeadlineElapsedMs = 0L
                    sleepEndOfChapter = false
                    sleepAnchorChapterIndex = -1
                    syncTrackingAndAudioStateLocked(false)
                } else {
                    target = candidate
                }
            } else {
                skippedGap = false
                target = null
                completedAtEnd = true
                val endMs = effectiveTotalDurationMs()
                currentGlobalPositionMs = endMs
                currentTrackLocalMs = manifest.tracks.getOrNull(currentTrackIndex)?.durationMs?.coerceAtLeast(0L) ?: currentTrackLocalMs
                releasePlayerLocked()
                hasAudioFocus = false
                awaitingFocusGeneration = 0L
                sessionCounter.incrementAndGet()
                playingFlag.set(true)
                pausedFlag.set(true)
                sleepDeadlineElapsedMs = 0L
                sleepEndOfChapter = false
                sleepAnchorChapterIndex = -1
                syncTrackingAndAudioStateLocked(false)
            }
        }
        if (stoppedForSleep) {
            scheduler.removeCallbacks(tickRunnable)
            persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
            refreshMediaService()
            listener?.onWarning("Sleep timer paused playback.")
            notifyListener()
        } else if (target != null) {
            if (skippedGap) listener?.onWarning("Skipped missing track in audiobook manifest.")
            startAtTarget(target, requestService = false)
        } else {
            scheduler.removeCallbacks(tickRunnable)
            persistState(
                syncCommit = true,
                event = ProgressEvent.AUDIO_CHAPTER_COMPLETE,
                reachedEnd = true,
                flushTime = true,
            )
            refreshMediaService()
            notifyListener()
        }
    }

    private fun onPlayerError(originPlayer: AudiobookPlayerBackend, expectedSeq: Long, what: Int, extra: Int) {
        val serverDied = what == MediaPlayer.MEDIA_ERROR_SERVER_DIED
        val isCurrent = synchronized(lock) {
            if (player !== originPlayer || commandSeq != expectedSeq) return@synchronized false
            if (serverDied) {
                commandSeq++
                sessionCounter.incrementAndGet()
                hasAudioFocus = false
                awaitingFocusGeneration = 0L
                releasePlayerLocked()
                if (playingFlag.get()) pausedFlag.set(true)
                syncTrackingAndAudioStateLocked(false)
            }
            true
        }
        if (!isCurrent) return
        if (serverDied) {
            scheduler.removeCallbacks(tickRunnable)
            persistState(syncCommit = true, event = ProgressEvent.CHECKPOINT, reachedEnd = false, flushTime = true)
            refreshMediaService()
            notifyListener()
        } else {
            pauseIfPlaying(immediate = true)
        }
        listener?.onError("Playback error ($what/$extra)")
    }

    private fun pollPlaybackProgress() {
        val shouldPauseSleep = synchronized(lock) {
            val mp = player
            if (mp == null || !isPrepared || !playingFlag.get() || pausedFlag.get()) return@synchronized false
            try {
                val localMs = mp.currentPositionMs.coerceAtLeast(0L)
                val newGlobal = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                val newChapter = AudiobookTimeline.chapterIndexAtPosition(manifest.chapters, currentTrackIndex, localMs, newGlobal)
                val chapterChanged = newChapter != currentChapterIndex
                currentTrackLocalMs = localMs
                currentGlobalPositionMs = newGlobal
                currentChapterIndex = newChapter
                if (chapterChanged) refreshMediaService()
                if (kotlin.math.abs(newGlobal - lastPersistedMs) >= 2_000L) persistState(syncCommit = false)
                if (sleepEndOfChapter && sleepAnchorChapterIndex >= 0 && !isSameChapterBoundary(newChapter, sleepAnchorChapterIndex)) {
                    return@synchronized true
                }
                if (sleepDeadlineElapsedMs > 0L && elapsedRealtimeMs() >= sleepDeadlineElapsedMs) {
                    return@synchronized true
                }
            } catch (_: Exception) {}
            false
        }
        if (shouldPauseSleep) {
            clearSleepTimer()
            pauseIfPlaying(immediate = true)
            listener?.onWarning("Sleep timer paused playback.")
        } else {
            notifyListener()
        }
    }

    private fun isSameChapterBoundary(aIdx: Int, bIdx: Int): Boolean {
        if (aIdx == bIdx) return true
        val a = manifest.chapters.getOrNull(aIdx) ?: return false
        val b = manifest.chapters.getOrNull(bIdx) ?: return false
        return a.trackIndex == b.trackIndex && a.startMs == b.startMs
    }

    private fun updateTrackDurationInManifest(trackIdx: Int, measuredDurationMs: Long) {
        val updatedTracks = manifest.tracks.mapIndexed { idx, t ->
            if (idx == trackIdx) t.copy(durationMs = measuredDurationMs) else t
        }
        val starts = AudiobookTimeline.trackGlobalStarts(updatedTracks)
        val total = updatedTracks.sumOf { it.durationMs.coerceAtLeast(0L) }
        val updatedChapters = manifest.chapters.map { ch ->
            val t = updatedTracks.getOrNull(ch.trackIndex)
            val tStart = starts.getOrElse(ch.trackIndex) { 0L }
            val endLocal = if (ch.endMs > ch.startMs) ch.endMs else (t?.durationMs ?: ch.startMs)
            ch.copy(endMs = endLocal, globalStartMs = tStart + ch.startMs, globalEndMs = tStart + endLocal)
        }
        manifest = manifest.copy(
            totalDurationMs = maxOf(manifest.totalDurationMs, total),
            tracks = updatedTracks,
            chapters = updatedChapters,
        )
        manifestRevision++
    }

    private fun effectiveTotalDurationMs(): Long {
        val sumTracks = manifest.tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
        return maxOf(manifest.totalDurationMs, sumTracks)
    }

    private fun currentChapterTitle(): String =
        manifest.chapters.getOrNull(currentChapterIndex)?.title ?: manifest.title

    private fun seekMediaPlayer(mp: AudiobookPlayerBackend, localMs: Long) {
        try {
            mp.seekTo(localMs.coerceAtLeast(0L))
        } catch (e: Exception) {
            logWarn("seekTo($localMs) failed", e)
        }
    }

    private fun applySpeedLocked(mp: AudiobookPlayerBackend) {
        try {
            mp.setSpeed(currentSpeed)
        } catch (e: Exception) {
            logWarn("setSpeed($currentSpeed) failed", e)
        }
    }

    private fun releasePlayerLocked() {
        val mp = player
        player = null
        isPrepared = false
        preparedTrackIndex = -1
        if (mp != null) {
            detachAndReleaseBackend(mp)
        }
    }

    private fun detachAndReleaseBackend(mp: AudiobookPlayerBackend) {
        try { mp.setOnCompletionListener {} } catch (_: Exception) {}
        try { mp.setOnErrorListener { _, _ -> false } } catch (_: Exception) {}
        try { mp.stop() } catch (_: Exception) {}
        try { mp.release() } catch (_: Exception) {}
    }

    private fun scheduleTick() {
        scheduler.removeCallbacks(tickRunnable)
        scheduler.postDelayed(tickRunnable, 400L)
    }

    private fun syncTrackingAndAudioStateLocked(isActivelyPlaying: Boolean) {
        val enabled = trackingEnabledProvider()
        val drained = sessionTracker.setTrackingEnabled(enabled)
        if (drained > 0L) pendingTrackingSeconds += drained
        sessionTracker.setAudioPlaying(isActivelyPlaying)
    }

    private fun flushListeningSeconds(): Long = synchronized(lock) {
        val enabled = trackingEnabledProvider()
        val fromToggle = sessionTracker.setTrackingEnabled(enabled)
        val fromFlush = if (enabled) sessionTracker.flushSeconds() else 0L
        val total = pendingTrackingSeconds + fromToggle + fromFlush
        pendingTrackingSeconds = 0L
        total.coerceAtLeast(0L)
    }

    private fun persistState(
        syncCommit: Boolean,
        event: ProgressEvent = ProgressEvent.CHECKPOINT,
        reachedEnd: Boolean = false,
        flushTime: Boolean = true,
    ) {
        val addSec = if (flushTime) flushListeningSeconds() else 0L
        lastPersistedMs = currentGlobalPositionMs
        statePersistence.save(currentState(), syncCommit = syncCommit)
        try {
            val sec = (currentGlobalPositionMs / 1000L).toInt().coerceAtLeast(0)
            progressRecorder.record(
                bookId = bookId,
                chapterIndex = currentChapterIndex,
                seconds = sec,
                addSeconds = addSec,
                reachedEnd = reachedEnd,
                event = event,
                modality = ActivityModality.LISTENING,
            )
        } catch (_: Exception) {}
    }

    private fun refreshMediaService() {
        if (!playingFlag.get()) return
        serviceBridge.refresh(
            title = manifest.title,
            subtitle = currentChapterTitle(),
            album = manifest.author,
            positionMs = currentGlobalPositionMs,
            durationMs = effectiveTotalDurationMs(),
            speed = currentSpeed,
        )
    }

    private fun notifyListener() {
        val snap = snapshot()
        scheduler.post { listener?.onStateChanged(snap) }
    }

    private fun logWarn(msg: String, e: Throwable? = null) {
        try {
            if (e != null) Log.w(TAG, msg, e) else Log.w(TAG, msg)
        } catch (_: Throwable) {}
    }

    private fun logError(msg: String, e: Throwable? = null) {
        try {
            if (e != null) Log.e(TAG, msg, e) else Log.e(TAG, msg)
        } catch (_: Throwable) {}
    }

    fun snapshot(): Snapshot {
        val sleepRem = if (sleepDeadlineElapsedMs > 0L) {
            (sleepDeadlineElapsedMs - elapsedRealtimeMs()).coerceAtLeast(0L)
        } else {
            0L
        }
        return Snapshot(
            isPlaying = playingFlag.get(),
            isPaused = pausedFlag.get(),
            globalPositionMs = currentGlobalPositionMs,
            totalDurationMs = effectiveTotalDurationMs(),
            chapterIndex = currentChapterIndex,
            chapterTitle = currentChapterTitle(),
            trackIndex = currentTrackIndex,
            playbackSpeed = currentSpeed,
            sleepRemainingMs = sleepRem,
            sleepEndOfChapter = sleepEndOfChapter,
            trackLocalMs = currentTrackLocalMs,
            manifestRevision = manifestRevision,
        )
    }

    companion object {
        private const val TAG = "LocalAudiobookCtrl"
        private val retentionLock = Any()

        @Volatile
        private var retainedController: LocalAudiobookPlaybackController? = null

        /**
         * Returns the active retained controller when recreating an Activity for the same book,
         * or retires any controller owned by a different book and retains a newly created one.
         */
        fun acquireOrCreate(
            bookId: String,
            create: () -> LocalAudiobookPlaybackController,
        ): Pair<LocalAudiobookPlaybackController, Boolean> {
            synchronized(retentionLock) {
                val existing = retainedController
                if (existing != null && existing.bookId == bookId) {
                    return existing to true
                }
                if (existing != null) {
                    existing.retireAsSuperseded()
                    retainedController = null
                }
                val created = create()
                retainedController = created
                return created to false
            }
        }

        private fun clearRetainedIfSame(controller: LocalAudiobookPlaybackController) {
            synchronized(retentionLock) {
                if (retainedController === controller) {
                    retainedController = null
                }
            }
        }

        internal fun clearRetainedForTest() {
            synchronized(retentionLock) {
                retainedController = null
            }
        }
    }
}
