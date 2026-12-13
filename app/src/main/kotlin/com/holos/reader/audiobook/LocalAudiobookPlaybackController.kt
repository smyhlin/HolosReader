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
import com.holos.reader.tts.MediaPlaybackController
import com.holos.reader.tts.ReaderAudioService
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Android `MediaPlayer` playback controller for local authored audiobooks (#214).
 *
 * Strictly independent of TTS engines (`HolosEngineHolder`, `TtsPlaybackController`, `OfflineAudioCache`):
 * - Plays directly from `STORED` tracks inside the packaged library file via `(fd, offset, length)`
 * - Supports chapter seeking, speed control (0.5x..2.5x), sleep timer, background playback,
 *   `MediaSession` / notification controls, manifest-gap skipping, and offline cold resume
 */
class LocalAudiobookPlaybackController(
    context: Context,
    private val bookId: String,
    private val bookFile: File,
    initialManifest: AudiobookManifest,
    private val stateStore: LocalAudiobookStateStore = LocalAudiobookStateStore(context),
    private val db: BookDatabase = BookDatabase(context),
) : MediaPlaybackController {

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
    )

    private val appCtx = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    var manifest: AudiobookManifest = initialManifest
        private set

    private var player: MediaPlayer? = null
    private var preparedTrackIndex: Int = -1
    private var isPrepared: Boolean = false
    private val playingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)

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
    var listener: Listener? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!playingFlag.get() || pausedFlag.get()) return
            pollPlaybackProgress()
            mainHandler.postDelayed(this, 400L)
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
                    val localMs = mp.currentPosition.toLong().coerceAtLeast(0L)
                    currentTrackLocalMs = localMs
                    currentGlobalPositionMs = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                } catch (_: Exception) {}
            }
        }
        return currentGlobalPositionMs
    }
    fun getCurrentChapterIndex(): Int = currentChapterIndex

    fun restoreSavedState(): AudiobookPlaybackState {
        val saved = stateStore.load(bookId)
        if (saved != null) {
            currentSpeed = saved.playbackSpeed.coerceIn(LocalAudiobookStateStore.MIN_SPEED, LocalAudiobookStateStore.MAX_SPEED)
            val useTrackAnchor = saved.trackIndex in manifest.tracks.indices &&
                (saved.trackLocalMs >= 0L || manifest.tracks[saved.trackIndex].durationMs <= 0L)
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
        } else {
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
            currentSpeed = 1.0f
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
        updatedAtMs = System.currentTimeMillis(),
        trackLocalMs = currentTrackLocalMs,
    )

    fun startOrResume() {
        if (playingFlag.get() && !pausedFlag.get()) return
        if (playingFlag.get() && pausedFlag.get()) {
            ReaderAudioService.requestResume(appCtx)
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
        val nextIdx = (currentChapterIndex + 1).coerceAtMost(manifest.chapters.lastIndex)
        if (nextIdx != currentChapterIndex) {
            seekToChapter(nextIdx, autoPlay = playingFlag.get() && !pausedFlag.get())
        }
    }

    fun prevChapter() {
        val curCh = manifest.chapters.getOrNull(currentChapterIndex)
        val withinChapterMs = if (curCh != null) currentGlobalPositionMs - curCh.globalStartMs else 0L
        val targetIdx = if (withinChapterMs > 3_000L || currentChapterIndex == 0) {
            currentChapterIndex
        } else {
            (currentChapterIndex - 1).coerceAtLeast(0)
        }
        seekToChapter(targetIdx, autoPlay = playingFlag.get() && !pausedFlag.get())
    }

    fun skipRelativeMs(deltaMs: Long) {
        seekToGlobalMs((currentGlobalPositionMs + deltaMs).coerceAtLeast(0L))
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
            currentTrackIndex = resolved.trackIndex
            currentTrackLocalMs = resolved.trackLocalMs
            currentGlobalPositionMs = resolved.globalPositionMs
            currentChapterIndex = resolved.chapterIndex

            if (isPrepared && preparedTrackIndex == resolved.trackIndex && player != null) {
                seekMediaPlayer(player!!, resolved.trackLocalMs)
                if (shouldPlay && !player!!.isPlaying) {
                    applySpeedLocked(player!!)
                    player!!.start()
                    playingFlag.set(true)
                    pausedFlag.set(false)
                    scheduleTick()
                }
            } else if (shouldPlay) {
                startAtTargetLocked(resolved, requestService = !playingFlag.get())
            } else {
                // Prepare lazily or update position cleanly while paused/stopped
                if (isPrepared && preparedTrackIndex != resolved.trackIndex) {
                    releasePlayerLocked()
                }
            }
        }
        persistState(syncCommit = true)
        refreshMediaService()
        notifyListener()
    }

    fun setSpeed(speed: Float) {
        synchronized(lock) {
            currentSpeed = speed.coerceIn(LocalAudiobookStateStore.MIN_SPEED, LocalAudiobookStateStore.MAX_SPEED)
            val mp = player
            // Nonzero playbackParams starts a prepared MediaPlayer. While paused, only
            // save the request; resumeIfPaused applies it after focus is granted.
            if (mp != null && isPrepared && playingFlag.get() && !pausedFlag.get()) {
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
            SystemClock.elapsedRealtime() + minutes.toLong() * 60_000L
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
            val mp = player
            if (mp != null && isPrepared) {
                try {
                    if (mp.isPlaying) {
                        val localMs = mp.currentPosition.toLong().coerceAtLeast(0L)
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
                    Log.w(TAG, "pauseIfPlaying failed", e)
                }
            }
            if (playingFlag.get()) pausedFlag.set(true)
        }
        mainHandler.removeCallbacks(tickRunnable)
        persistState(syncCommit = true)
        refreshMediaService()
        notifyListener()
    }

    override fun resumeIfPaused(): Boolean {
        val resumed = synchronized(lock) {
            if (!playingFlag.get() || !pausedFlag.get()) return@synchronized false
            val mp = player
            if (mp != null && isPrepared) {
                try {
                    applySpeedLocked(mp)
                    mp.start()
                    pausedFlag.set(false)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "resumeIfPaused failed", e)
                    false
                }
            } else {
                val target = AudiobookTimeline.resolveTrackTarget(
                    manifest = manifest,
                    trackIndex = currentTrackIndex,
                    trackLocalMs = currentTrackLocalMs,
                    chapterIndexHint = currentChapterIndex,
                ) ?: AudiobookTimeline.resolveTarget(manifest, currentGlobalPositionMs)
                    ?: return@synchronized false
                startAtTargetLocked(target, requestService = false)
                true
            }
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
            ReaderAudioService.requestResume(appCtx)
            true
        } else {
            pauseIfPlaying(immediate)
            false
        }
    }

    override fun stop() {
        synchronized(lock) {
            val mp = player
            // An asynchronous seek while paused may not have reached the decoder yet.
            if (mp != null && isPrepared && !pausedFlag.get()) {
                try {
                    val localMs = mp.currentPosition.toLong().coerceAtLeast(0L)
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
        }
        mainHandler.removeCallbacks(tickRunnable)
        persistState(syncCommit = true)
        notifyListener()
    }

    override fun onAudioFocusGranted(generation: Long) {
        if (generation != sessionCounter.get()) return
        synchronized(lock) {
            val mp = player
            if (mp != null && isPrepared && playingFlag.get() && !pausedFlag.get() && !mp.isPlaying) {
                try {
                    applySpeedLocked(mp)
                    mp.start()
                } catch (e: Exception) {
                    Log.w(TAG, "start on focus grant failed", e)
                }
            }
        }
        scheduleTick()
        notifyListener()
    }

    override fun onAudioFocusDenied(generation: Long) {
        if (generation != sessionCounter.get()) return
        pauseIfPlaying(immediate = true)
    }

    fun release(stopService: Boolean) {
        stop()
        if (stopService && ReaderAudioService.activeController === this) {
            ReaderAudioService.activeController = null
            ReaderAudioService.onSkipNextAction = null
            ReaderAudioService.onSkipPrevAction = null
            ReaderAudioService.onSeekFractionAction = null
            ReaderAudioService.activeNotificationTargetActivity = null
            ReaderAudioService.stop(appCtx)
        }
    }

    fun bindToMediaService() {
        ReaderAudioService.activeController = this
        ReaderAudioService.activeNotificationTargetActivity = com.holos.reader.ui.LocalAudiobookActivity::class.java
        ReaderAudioService.onSkipNextAction = { mainHandler.post { nextChapter() } }
        ReaderAudioService.onSkipPrevAction = { mainHandler.post { prevChapter() } }
        ReaderAudioService.onSeekFractionAction = { frac ->
            mainHandler.post {
                val total = effectiveTotalDurationMs()
                if (total > 0L) seekToGlobalMs((total * frac.coerceIn(0f, 1f)).toLong())
            }
        }
    }

    private fun startAtTarget(target: ResolvedPlaybackTarget, requestService: Boolean) {
        synchronized(lock) {
            startAtTargetLocked(target, requestService)
        }
        notifyListener()
    }

    private fun startAtTargetLocked(target: ResolvedPlaybackTarget, requestService: Boolean) {
        val track = manifest.tracks.getOrNull(target.trackIndex)
        if (track == null || track.missing) {
            listener?.onError("Track ${target.trackIndex} is unavailable.")
            return
        }
        val span = LocalAudiobookImporter.findStoredZipEntrySpan(bookFile, track.zipEntryPath)
        if (span == null) {
            listener?.onError("Unable to locate audio stream '${track.zipEntryPath}' inside audiobook.")
            return
        }

        releasePlayerLocked()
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
            val measuredDur = mp.duration.toLong().coerceAtLeast(0L)
            if (measuredDur > 0L && track.durationMs <= 0L) {
                updateTrackDurationInManifest(target.trackIndex, measuredDur)
            }

            player = mp
            preparedTrackIndex = target.trackIndex
            isPrepared = true
            currentTrackIndex = target.trackIndex
            currentTrackLocalMs = target.trackLocalMs
            currentGlobalPositionMs = target.globalPositionMs
            currentChapterIndex = target.chapterIndex

            if (target.trackLocalMs > 0L) seekMediaPlayer(mp, target.trackLocalMs)
            applySpeedLocked(mp)

            mp.setOnCompletionListener { mainHandler.post { onTrackCompleted() } }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                mainHandler.post {
                    pauseIfPlaying(immediate = true)
                    listener?.onError("Playback error ($what/$extra)")
                }
                true
            }

            playingFlag.set(true)
            pausedFlag.set(false)
            mp.start()
            scheduleTick()

            bindToMediaService()
            val gen = sessionCounter.incrementAndGet()
            val chTitle = currentChapterTitle()
            if (requestService) {
                ReaderAudioService.start(
                    context = appCtx,
                    title = manifest.title,
                    subtitle = chTitle,
                    bookId = bookId,
                    album = manifest.author,
                    positionMs = currentGlobalPositionMs,
                    durationMs = effectiveTotalDurationMs(),
                    speed = currentSpeed,
                    sessionGen = gen,
                )
            } else {
                refreshMediaService()
            }
            persistState(syncCommit = false)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare/start MediaPlayer for track ${track.index}", e)
            try { mp.release() } catch (_: Exception) {}
            player = null
            isPrepared = false
            playingFlag.set(false)
            pausedFlag.set(false)
            listener?.onError("Unable to play audio track: ${e.message}")
        }
    }

    private fun onTrackCompleted() {
        val nextTrack = AudiobookTimeline.nextPlayableTrackIndex(manifest.tracks, currentTrackIndex)
        if (nextTrack != null) {
            val skippedGap = nextTrack > currentTrackIndex + 1
            if (skippedGap) listener?.onWarning("Skipped missing track in audiobook manifest.")
            val starts = AudiobookTimeline.trackGlobalStarts(manifest.tracks)
            val nextGlobal = starts[nextTrack]
            val target = ResolvedPlaybackTarget(
                trackIndex = nextTrack,
                trackLocalMs = 0L,
                globalPositionMs = nextGlobal,
                chapterIndex = AudiobookTimeline.chapterIndexAtPosition(manifest.chapters, nextTrack, 0L, nextGlobal),
                skippedMissingTrack = skippedGap,
            )
            startAtTarget(target, requestService = false)
        } else {
            currentGlobalPositionMs = effectiveTotalDurationMs()
            pauseIfPlaying(immediate = true)
            clearSleepTimer()
            persistState(syncCommit = true)
            notifyListener()
        }
    }

    private fun pollPlaybackProgress() {
        val shouldPauseSleep = synchronized(lock) {
            val mp = player
            if (mp == null || !isPrepared || !playingFlag.get() || pausedFlag.get()) return@synchronized false
            try {
                val localMs = mp.currentPosition.toLong().coerceAtLeast(0L)
                val newGlobal = AudiobookTimeline.toGlobalMs(manifest.tracks, currentTrackIndex, localMs)
                val newChapter = AudiobookTimeline.chapterIndexAtPosition(manifest.chapters, currentTrackIndex, localMs, newGlobal)
                val chapterChanged = newChapter != currentChapterIndex
                currentTrackLocalMs = localMs
                currentGlobalPositionMs = newGlobal
                currentChapterIndex = newChapter
                if (chapterChanged) refreshMediaService()
                if (kotlin.math.abs(newGlobal - lastPersistedMs) >= 2_000L) persistState(syncCommit = false)
                if (sleepEndOfChapter && sleepAnchorChapterIndex >= 0 && newChapter != sleepAnchorChapterIndex) {
                    return@synchronized true
                }
                if (sleepDeadlineElapsedMs > 0L && SystemClock.elapsedRealtime() >= sleepDeadlineElapsedMs) {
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
    }

    private fun effectiveTotalDurationMs(): Long {
        val sumTracks = manifest.tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
        return maxOf(manifest.totalDurationMs, sumTracks)
    }

    private fun currentChapterTitle(): String =
        manifest.chapters.getOrNull(currentChapterIndex)?.title ?: manifest.title

    private fun seekMediaPlayer(mp: MediaPlayer, localMs: Long) {
        val clamped = localMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.seekTo(clamped.toLong(), MediaPlayer.SEEK_CLOSEST)
            } else {
                mp.seekTo(clamped)
            }
        } catch (e: Exception) {
            Log.w(TAG, "seekTo($clamped) failed", e)
        }
    }

    private fun applySpeedLocked(mp: MediaPlayer) {
        try {
            val params = mp.playbackParams
            if (params.speed != currentSpeed) {
                params.speed = currentSpeed
                mp.playbackParams = params
            }
        } catch (e: Exception) {
            Log.w(TAG, "setSpeed($currentSpeed) failed", e)
        }
    }

    private fun releasePlayerLocked() {
        val mp = player
        player = null
        isPrepared = false
        preparedTrackIndex = -1
        if (mp != null) {
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
    }

    private fun scheduleTick() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, 400L)
    }

    private fun persistState(syncCommit: Boolean) {
        lastPersistedMs = currentGlobalPositionMs
        stateStore.save(currentState(), syncCommit = syncCommit)
        try {
            val sec = (currentGlobalPositionMs / 1000L).toInt().coerceAtLeast(0)
            db.updateProgress(bookId, currentChapterIndex, sec, 0L, false)
        } catch (_: Exception) {}
    }

    private fun refreshMediaService() {
        if (!playingFlag.get()) return
        ReaderAudioService.refresh(
            context = appCtx,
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
        mainHandler.post { listener?.onStateChanged(snap) }
    }

    fun snapshot(): Snapshot {
        val sleepRem = if (sleepDeadlineElapsedMs > 0L) {
            (sleepDeadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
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
        )
    }

    companion object {
        private const val TAG = "LocalAudiobookCtrl"
    }
}
