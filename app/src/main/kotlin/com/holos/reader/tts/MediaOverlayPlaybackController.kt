package com.holos.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.holos.reader.epub.EpubMediaOverlayParser
import com.holos.reader.epub.MediaOverlayClip
import com.holos.reader.epub.MediaOverlayDocument
import com.holos.reader.epub.ParsedChapter
import com.holos.reader.epub.ResolvedClipTarget
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

enum class AudioPlaybackMode(val code: String) {
    SYNTHESIZED_TTS("SYNTHESIZED_TTS"),
    MEDIA_OVERLAY("MEDIA_OVERLAY");

    companion object {
        fun fromCode(code: String?): AudioPlaybackMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYNTHESIZED_TTS
    }
}

data class MediaOverlayResumeState(
    val chapterIndex: Int,
    val clipIndex: Int,
    val audioPositionMs: Long,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Lightweight SharedPreferences persistence for offline EPUB Media Overlay resume positions
 * keyed by bookId (requires zero SQLite schema migrations).
 */
class MediaOverlayResumeStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) {
        if (bookId.isBlank()) return
        val key = keyFor(bookId)
        val encoded = "$chapterIndex|$clipIndex|${audioPositionMs.coerceAtLeast(0L)}|${System.currentTimeMillis()}"
        prefs.edit().putString(key, encoded).apply()
    }

    fun load(bookId: String): MediaOverlayResumeState? {
        if (bookId.isBlank()) return null
        val raw = prefs.getString(keyFor(bookId), null) ?: return null
        val parts = raw.split('|')
        if (parts.size < 3) return null
        val ch = parts[0].toIntOrNull() ?: return null
        val clip = parts[1].toIntOrNull() ?: return null
        val pos = parts[2].toLongOrNull() ?: return null
        val ts = parts.getOrNull(3)?.toLongOrNull() ?: 0L
        return MediaOverlayResumeState(ch, clip, pos.coerceAtLeast(0L), ts)
    }

    fun clear(bookId: String) {
        if (bookId.isBlank()) return
        prefs.edit().remove(keyFor(bookId)).apply()
    }

    private fun keyFor(bookId: String): String = "mo_resume_$bookId"

    companion object {
        private const val PREFS_NAME = "holos_media_overlay_resume"
    }
}

data class MediaOverlayFallbackEvent(
    val clipIndex: Int,
    val audioPath: String?,
    val reason: String,
    val recoveredBySkipping: Boolean,
)

/**
 * Local authored-audio playback controller for EPUB 3 Media Overlays (SMIL 3.0) (#207).
 *
 * Uses Android Framework [MediaPlayer] (zero AndroidX) with exact millisecond clip boundaries,
 * seamless adjacent-clip playback when consecutive clips share a contiguous audio file,
 * skippable/escapable structure support (note skip & return), playback speed control,
 * missing/invalid audio graceful fallback, and background seek/resume via [ReaderAudioService].
 */
internal interface OverlayAudioPlayer {
    val isPlaying: Boolean
    val currentPositionMs: Long
    val durationMs: Long
    fun seekToMs(positionMs: Long)
    fun setSpeed(speed: Float, keepPaused: Boolean)
    fun start()
    fun pause()
    fun setOnCompletionListener(listener: (() -> Unit)?)
    fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?)
    fun release()
}

internal interface OverlayMainPoster {
    fun post(runnable: Runnable)
    fun postDelayed(runnable: Runnable, delayMs: Long)
    fun removeCallbacks(runnable: Runnable)
}

internal interface OverlayResumePersistence {
    fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long)
}

class MediaOverlayPlaybackController internal constructor(
    private val appContext: Context?,
    private val resumePersistence: OverlayResumePersistence,
    private val mainPoster: OverlayMainPoster,
    private val playerFactory: ((File, String) -> OverlayAudioPlayer?)?,
    private val audioExtractor: ((File, String) -> File?)?,
    private val ioExecutor: Executor? = null,
) : ReaderPlaybackController, AutoCloseable {

    constructor(context: Context) : this(
        appContext = context.applicationContext,
        resumePersistence = object : OverlayResumePersistence {
            private val store = MediaOverlayResumeStore(context.applicationContext)
            override fun save(bookId: String, chapterIndex: Int, clipIndex: Int, audioPositionMs: Long) {
                store.save(bookId, chapterIndex, clipIndex, audioPositionMs)
            }
        },
        mainPoster = object : OverlayMainPoster {
            private val handler = Handler(Looper.getMainLooper())
            override fun post(runnable: Runnable) {
                handler.post(runnable)
            }
            override fun postDelayed(runnable: Runnable, delayMs: Long) {
                handler.postDelayed(runnable, delayMs)
            }
            override fun removeCallbacks(runnable: Runnable) {
                handler.removeCallbacks(runnable)
            }
        },
        playerFactory = null,
        audioExtractor = null,
        ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "HolosOverlayIO").apply { isDaemon = true }
        },
    )

    interface Listener {
        fun onPlaybackStateChanged(isPlaying: Boolean, isPaused: Boolean, statusText: String)
        fun onActiveClipChanged(clip: MediaOverlayClip, target: ResolvedClipTarget?, chapterPositionMs: Long, totalDurationMs: Long)
        fun onMissingAudioFallback(event: MediaOverlayFallbackEvent)
        fun onChapterFinished()
        fun onError(message: String)
    }

    private data class NoteReturnPoint(
        val clipIndex: Int,
        val audioPositionMs: Long,
    )

    private data class PendingAsyncLoad(
        val gen: Long,
        val attempt: Long,
        val clipIndex: Int,
        val positionMs: Long,
        val navigationDirection: Int = 1,
    )

    private val playerLock = Any()

    private var mediaPlayer: OverlayAudioPlayer? = null
    private var loadedAudioFilePath: String? = null
    private var pendingAsyncLoad: PendingAsyncLoad? = null
    private var epubFile: File? = null
    private var bookId: String = ""
    private var overlayDoc: MediaOverlayDocument? = null
    private var parsedChapter: ParsedChapter? = null

    private val playingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val waitingForFocus = AtomicBoolean(false)
    private val sessionGen = AtomicLong(0L)
    private val playbackAttemptSeq = AtomicLong(0L)
    private val activeClipIdx = AtomicInteger(-1)
    private val noteReturnStack = ArrayDeque<NoteReturnPoint>()
    private val fallbackHistory = ArrayList<MediaOverlayFallbackEvent>()

    @Volatile
    private var currentSpeed: Float = 1.0f

    @Volatile
    private var skipNotesEnabled: Boolean = true

    @Volatile
    private var includedSkippableClipIndices: Set<Int> = emptySet()

    @Volatile
    private var pendingStartOffsetMs: Long = 0L

    @Volatile
    private var lastReportedAudioPosMs: Long = 0L

    @Volatile
    private var activePollRunnable: Runnable? = null

    @Volatile
    private var listener: Listener? = null

    private fun cancelActivePoll() {
        val current = activePollRunnable
        activePollRunnable = null
        if (current != null) {
            mainPoster.removeCallbacks(current)
        }
    }

    private fun schedulePoll(gen: Long, attempt: Long) {
        cancelActivePoll()
        val runnable = object : Runnable {
            override fun run() {
                if (activePollRunnable !== this) return
                if (sessionGen.get() != gen || playbackAttemptSeq.get() != attempt) return
                if (!playingFlag.get() || pausedFlag.get() || waitingForFocus.get()) return
                val doc = overlayDoc ?: return
                val idx = activeClipIdx.get()
                val clip = doc.clips.getOrNull(idx) ?: return
                val posMs = currentAudioPositionMs()
                lastReportedAudioPosMs = posMs

                val endMs = clip.clipEndMs
                if (endMs != null && posMs >= endMs - CLIP_END_TOLERANCE_MS) {
                    advanceAfterClip(idx, clip, gen = gen, expectedAttempt = attempt)
                    return
                }
                if (activePollRunnable === this &&
                    sessionGen.get() == gen &&
                    playbackAttemptSeq.get() == attempt &&
                    playingFlag.get() &&
                    !pausedFlag.get() &&
                    !waitingForFocus.get()
                ) {
                    mainPoster.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
        activePollRunnable = runnable
        mainPoster.postDelayed(runnable, POLL_INTERVAL_MS)
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    private val actuallyPlayingFlag = AtomicBoolean(false)
    /** True only while the underlying media player has actually started and not paused/stopped/released (R806). */
    val isActuallyPlaying: Boolean get() = actuallyPlayingFlag.get()

    override val isPlaying: Boolean get() = playingFlag.get()
    override val isPaused: Boolean get() = pausedFlag.get()
    override val currentSessionGeneration: Long get() = sessionGen.get()

    val currentClipIndex: Int get() = activeClipIdx.get()
    val currentClip: MediaOverlayClip? get() = overlayDoc?.clips?.getOrNull(activeClipIdx.get())
    val currentDocument: MediaOverlayDocument? get() = overlayDoc
    val playbackSpeed: Float get() = currentSpeed
    val isSkipNotesEnabled: Boolean get() = skipNotesEnabled
    val canReturnFromNote: Boolean get() = noteReturnStack.isNotEmpty()
    val recordedFallbacks: List<MediaOverlayFallbackEvent>
        get() = synchronized(fallbackHistory) { fallbackHistory.toList() }

    fun setSkipNotes(enabled: Boolean) {
        skipNotesEnabled = enabled
    }

    fun setPlaybackSpeed(speed: Float): Boolean {
        val clamped = speed.coerceIn(0.5f, 2.5f)
        val applied: Boolean
        synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp == null) {
                currentSpeed = clamped
                applied = false
            } else {
                applied = applySpeedLocked(mp, clamped)
                if (applied) {
                    currentSpeed = clamped
                }
            }
        }
        if (applied && playingFlag.get()) {
            val paused = pausedFlag.get()
            listener?.onPlaybackStateChanged(
                isPlaying = true,
                isPaused = paused,
                statusText = if (paused) "Paused" else "Playing Media Overlay",
            )
        }
        return applied
    }

    fun currentAudioPositionMs(): Long = synchronized(playerLock) {
        val mp = mediaPlayer ?: return lastReportedAudioPosMs
        try {
            mp.currentPositionMs.coerceAtLeast(0L)
        } catch (_: Exception) {
            lastReportedAudioPosMs
        }
    }

    fun currentChapterTimingMs(): Pair<Long, Long> {
        val doc = overlayDoc ?: return 0L to 0L
        val included = includedSkippableClipIndices
        val total = EpubMediaOverlayParser.computePlayableDurationMs(
            doc = doc,
            skipNotes = skipNotesEnabled,
            includedSkippableClipIndices = included,
        ).coerceAtLeast(1L)
        val pending = synchronized(playerLock) {
            pendingAsyncLoad?.takeIf {
                it.gen == sessionGen.get() &&
                    playbackAttemptSeq.get() == it.attempt &&
                    playingFlag.get() &&
                    it.navigationDirection >= 0
            }
        }
        val idx = (pending?.clipIndex ?: activeClipIdx.get()).coerceAtLeast(0)
        val audioPos = pending?.positionMs ?: currentAudioPositionMs()
        val pos = EpubMediaOverlayParser.computeChapterPositionMs(
            clips = doc.clips,
            clipIndex = idx,
            audioPositionMs = audioPos,
            skipNotes = skipNotesEnabled,
            includedSkippableClipIndices = included,
        ).coerceIn(0L, total)
        return pos to total
    }

    /**
     * Starts Media Overlay playback for [doc] at [startClipIndex] (optionally offset by
     * [initialAudioPositionMs]). Returns the new session generation (> 0) on start, or 0L if empty.
     */
    fun startOverlay(
        bookId: String,
        epubFile: File,
        doc: MediaOverlayDocument,
        chapter: ParsedChapter,
        startClipIndex: Int = 0,
        initialAudioPositionMs: Long? = null,
        speed: Float = 1.0f,
        skipNotes: Boolean = true,
        requireFocusGrant: Boolean = false,
        allowSkippableStart: Boolean = false,
    ): Long {
        if (doc.clips.isEmpty()) return 0L
        stopInternal(clearReturnStack = true, notifyState = false)

        this.bookId = bookId
        this.epubFile = epubFile
        this.overlayDoc = doc
        this.parsedChapter = chapter
        this.currentSpeed = speed.coerceIn(0.5f, 2.5f)
        this.skipNotesEnabled = skipNotes
        synchronized(fallbackHistory) { fallbackHistory.clear() }

        val resolvedStartIdx = if (allowSkippableStart && startClipIndex in doc.clips.indices) {
            startClipIndex
        } else {
            EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, startClipIndex, skipNotes)
                ?: return 0L
        }
        includedSkippableClipIndices = if (allowSkippableStart && doc.clips[resolvedStartIdx].isSkippable) {
            setOf(resolvedStartIdx)
        } else {
            emptySet()
        }

        val gen = sessionGen.incrementAndGet()
        playingFlag.set(true)
        pausedFlag.set(false)
        waitingForFocus.set(requireFocusGrant)
        activeClipIdx.set(resolvedStartIdx)
        val startClip = doc.clips[resolvedStartIdx]
        pendingStartOffsetMs = initialAudioPositionMs?.coerceAtLeast(startClip.clipBeginMs) ?: startClip.clipBeginMs
        lastReportedAudioPosMs = pendingStartOffsetMs

        if (!requireFocusGrant) {
            playClipAt(resolvedStartIdx, explicitPositionMs = pendingStartOffsetMs, gen = gen)
        } else {
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Preparing Media Overlay…")
        }
        return gen
    }

    override fun onAudioFocusGranted(generation: Long) {
        if (sessionGen.get() != generation || !playingFlag.get()) return
        if (waitingForFocus.compareAndSet(true, false)) {
            if (pausedFlag.get()) return
            val hasPending = synchronized(playerLock) {
                val p = pendingAsyncLoad
                p != null && p.gen == generation && playbackAttemptSeq.get() == p.attempt && playingFlag.get()
            }
            if (hasPending) return
            val idx = activeClipIdx.get().coerceAtLeast(0)
            playClipAt(idx, explicitPositionMs = pendingStartOffsetMs, gen = generation, startPlaying = true)
        }
    }

    override fun onAudioFocusDenied(generation: Long) {
        if (sessionGen.get() != generation) return
        waitingForFocus.set(false)
        pauseIfPlaying(immediate = true)
    }

    override fun pauseIfPlaying(immediate: Boolean) {
        if (!playingFlag.get() || pausedFlag.get()) return
        pausedFlag.set(true)
        cancelActivePoll()
        val posMs = synchronized(playerLock) {
            val mp = mediaPlayer
            val p = try {
                mp?.currentPositionMs?.coerceAtLeast(0L) ?: lastReportedAudioPosMs
            } catch (_: Exception) {
                lastReportedAudioPosMs
            }
            try {
                if (mp?.isPlaying == true) { mp.pause(); actuallyPlayingFlag.set(false) }
            } catch (_: Exception) {
            }
            p
        }
        lastReportedAudioPosMs = posMs
        persistResumeCheckpoint(posMs)
        listener?.onPlaybackStateChanged(isPlaying = true, isPaused = true, statusText = "Paused")
    }

    override fun resumeIfPaused(): Boolean {
        val gen: Long
        var hasCurrentPending = false
        val attempt: Long
        val started: Boolean
        synchronized(playerLock) {
            if (!playingFlag.get() || !pausedFlag.get()) return false
            pausedFlag.set(false)
            waitingForFocus.set(false)
            gen = sessionGen.get()
            val pending = pendingAsyncLoad
            if (pending != null &&
                pending.gen == gen &&
                playbackAttemptSeq.get() == pending.attempt &&
                playingFlag.get()
            ) {
                hasCurrentPending = true
                attempt = pending.attempt
                started = false
            } else {
                pendingAsyncLoad = null
                attempt = playbackAttemptSeq.incrementAndGet()
                val mp = mediaPlayer
                started = if (mp != null) {
                    try {
                        val idx = activeClipIdx.get()
                        val clipAudio = overlayDoc?.clips?.getOrNull(idx)?.audioPath
                        bindPlaybackListenersLocked(mp, gen, attempt, idx, clipAudio)
                        applySpeedLocked(mp, currentSpeed)
                        mp.start()
                actuallyPlayingFlag.set(true)
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, "MediaOverlay resume failed", e)
                        false
                    }
                } else {
                    false
                }
            }
        }
        if (hasCurrentPending) {
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Preparing Media Overlay…")
        } else if (started) {
            schedulePoll(gen, attempt)
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Playing Media Overlay")
        } else {
            val idx = activeClipIdx.get().coerceAtLeast(0)
            playClipAt(idx, explicitPositionMs = lastReportedAudioPosMs, gen = gen)
        }
        return true
    }

    override fun togglePause(immediate: Boolean): Boolean {
        if (!playingFlag.get()) return false
        return if (pausedFlag.get()) {
            resumeIfPaused()
            false
        } else {
            pauseIfPlaying(immediate)
            true
        }
    }

    /**
     * Seeks to a specific clip index (and optional audio offset in ms). Works while playing or paused
     * (including from background MediaSession seek).
     */
    fun seekToClip(clipIndex: Int, audioPositionMs: Long? = null, allowSkippable: Boolean = true): Boolean =
        seekToClipInternal(clipIndex, audioPositionMs, allowSkippable, navigationDirection = 1)

    private fun seekToClipInternal(
        clipIndex: Int,
        audioPositionMs: Long? = null,
        allowSkippable: Boolean = true,
        navigationDirection: Int = 1,
    ): Boolean {
        val doc = overlayDoc ?: return false
        if (clipIndex !in doc.clips.indices) return false
        val targetIdx = if (allowSkippable) {
            clipIndex
        } else {
            val resolved = if (navigationDirection < 0) {
                EpubMediaOverlayParser.previousPlayableClipIndex(doc.clips, clipIndex + 1, skipNotesEnabled)
            } else {
                EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, clipIndex, skipNotesEnabled)
            }
            resolved ?: return false
        }
        val clip = doc.clips[targetIdx]
        if (allowSkippable && clip.isSkippable) {
            includedSkippableClipIndices = includedSkippableClipIndices + targetIdx
        }
        val posMs = audioPositionMs?.coerceAtLeast(clip.clipBeginMs) ?: clip.clipBeginMs
        val gen = sessionGen.get()
        if (!playingFlag.get() || waitingForFocus.get()) {
            activeClipIdx.set(targetIdx)
            pendingStartOffsetMs = posMs
            lastReportedAudioPosMs = posMs
            persistResumeCheckpoint(posMs)
            emitActiveClip(clip, posMs)
            return true
        }
        playClipAt(
            targetIdx,
            explicitPositionMs = posMs,
            gen = gen,
            startPlaying = !pausedFlag.get(),
            navigationDirection = navigationDirection,
        )
        return true
    }

    /**
     * Seeks by chapter timeline fraction `0f..1f` (used by background MediaSession `onSeekTo`).
     */
    fun seekToFraction(fraction: Float): Boolean {
        val doc = overlayDoc ?: return false
        val included = includedSkippableClipIndices
        if (!EpubMediaOverlayParser.hasUnambiguousTimeline(doc, skipNotesEnabled, includedSkippableClipIndices = included)) return false
        val total = EpubMediaOverlayParser.computePlayableDurationMs(
            doc = doc,
            skipNotes = skipNotesEnabled,
            includedSkippableClipIndices = included,
        ).coerceAtLeast(1L)
        val targetChapterMs = (total * fraction.coerceIn(0f, 1f)).toLong()
        return seekToChapterPositionMs(targetChapterMs)
    }

    /**
     * Seeks by aggregate chapter millisecond timestamp.
     */
    fun seekToChapterPositionMs(chapterPositionMs: Long): Boolean {
        val doc = overlayDoc ?: return false
        val included = includedSkippableClipIndices
        if (!EpubMediaOverlayParser.hasUnambiguousTimeline(doc, skipNotesEnabled, includedSkippableClipIndices = included)) return false
        val durations = EpubMediaOverlayParser.resolveClipDurationsMs(doc)
        val (clip, withinMs) = EpubMediaOverlayParser.findClipAtChapterPositionMs(
            clips = doc.clips,
            chapterPositionMs = chapterPositionMs,
            skipNotes = skipNotesEnabled,
            resolvedDurationsMs = durations,
            includedSkippableClipIndices = included,
        ) ?: return false
        return seekToClip(clip.index, audioPositionMs = clip.clipBeginMs + withinMs, allowSkippable = true)
    }

    /**
     * Jumps to a footnote/endnote clip while pushing the current clip & millisecond position onto
     * the return stack so [returnFromNoteClip] restores the exact pre-note location.
     */
    fun jumpToNoteClip(noteClipIndex: Int): Boolean {
        val doc = overlayDoc ?: return false
        if (noteClipIndex !in doc.clips.indices) return false
        val curIdx = activeClipIdx.get()
        if (curIdx in doc.clips.indices) {
            noteReturnStack.addLast(NoteReturnPoint(curIdx, currentAudioPositionMs()))
        }
        return seekToClip(noteClipIndex, audioPositionMs = doc.clips[noteClipIndex].clipBeginMs, allowSkippable = true)
    }

    /**
     * Returns from a footnote/endnote clip back to the pre-note clip & millisecond offset.
     */
    fun returnFromNoteClip(): Boolean {
        val ret = noteReturnStack.removeLastOrNull() ?: return false
        return seekToClip(ret.clipIndex, audioPositionMs = ret.audioPositionMs, allowSkippable = true)
    }

    /**
     * Escapes the current escapable SMIL `<seq>` (e.g. footnote, sidebar, table, list).
     */
    fun escapeCurrentStructure(): Boolean {
        val doc = overlayDoc ?: return false
        val nextIdx = EpubMediaOverlayParser.escapeCurrentStructure(
            clips = doc.clips,
            currentIndex = activeClipIdx.get(),
            skipNotes = skipNotesEnabled,
        ) ?: return false
        return seekToClip(nextIdx, allowSkippable = true)
    }

    fun jumpClip(delta: Int): Boolean {
        val doc = overlayDoc ?: return false
        val cur = activeClipIdx.get().coerceAtLeast(0)
        val direction = if (delta < 0) -1 else 1
        val target = if (direction >= 0) {
            EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, cur + delta.coerceAtLeast(1), skipNotesEnabled)
        } else {
            EpubMediaOverlayParser.previousPlayableClipIndex(doc.clips, cur, skipNotesEnabled)
        } ?: return false
        return seekToClipInternal(target, allowSkippable = true, navigationDirection = direction)
    }

    override fun stop() {
        stopInternal(clearReturnStack = true, notifyState = true)
    }

    override fun close() {
        stopInternal(clearReturnStack = true, notifyState = false)
        (ioExecutor as? ExecutorService)?.shutdownNow()
    }

    private fun stopInternal(clearReturnStack: Boolean, notifyState: Boolean) {
        if (playingFlag.get()) {
            persistResumeCheckpoint(currentAudioPositionMs())
        }
        sessionGen.incrementAndGet()
        playbackAttemptSeq.incrementAndGet()
        playingFlag.set(false)
        pausedFlag.set(false)
        waitingForFocus.set(false)
        includedSkippableClipIndices = emptySet()
        cancelActivePoll()
        synchronized(playerLock) { pendingAsyncLoad = null }
        if (clearReturnStack) noteReturnStack.clear()
        releasePlayerLocked()
        if (notifyState) {
            listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Stopped")
        }
    }

    private fun advanceAfterClip(
        finishedIdx: Int,
        finishedClip: MediaOverlayClip,
        gen: Long,
        expectedAttempt: Long,
    ) {
        if (sessionGen.get() != gen || !playingFlag.get() || pausedFlag.get() || waitingForFocus.get()) return
        if (!playbackAttemptSeq.compareAndSet(expectedAttempt, expectedAttempt + 1L)) return
        val doc = overlayDoc ?: return
        // If we explicitly jumped into a single skippable note while skipNotes is enabled,
        // auto-return to the saved pre-note clip if there is no next clip in the same note seq.
        if (skipNotesEnabled && finishedClip.isSkippable && noteReturnStack.isNotEmpty()) {
            val nextInDoc = doc.clips.getOrNull(finishedIdx + 1)
            val staysInSameNote = nextInDoc != null &&
                finishedClip.escapableSeqId != null &&
                nextInDoc.escapableSeqId == finishedClip.escapableSeqId
            if (!staysInSameNote) {
                if (returnFromNoteClip()) return
            }
        }
        val nextIdx = EpubMediaOverlayParser.nextPlayableClipIndex(
            clips = doc.clips,
            startIndex = finishedIdx + 1,
            skipNotes = skipNotesEnabled,
        )
        if (nextIdx != null) {
            playClipAt(nextIdx, explicitPositionMs = null, gen = gen, previousClip = finishedClip)
        } else {
            // Reached end of chapter overlay
            cancelActivePoll()
            playingFlag.set(false)
            pausedFlag.set(false)
            synchronized(playerLock) { pendingAsyncLoad = null }
            releasePlayerLocked()
            listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Chapter finished")
            listener?.onChapterFinished()
        }
    }

    private fun nextCandidateInDirection(
        clips: List<MediaOverlayClip>,
        failedIdx: Int,
        navigationDirection: Int,
    ): Int? = if (navigationDirection < 0) {
        EpubMediaOverlayParser.previousPlayableClipIndex(clips, failedIdx, skipNotesEnabled)
    } else {
        EpubMediaOverlayParser.nextPlayableClipIndex(clips, failedIdx + 1, skipNotesEnabled)
    }

    private fun playClipAt(
        clipIndex: Int,
        explicitPositionMs: Long?,
        gen: Long,
        previousClip: MediaOverlayClip? = null,
        startPlaying: Boolean = true,
        navigationDirection: Int = 1,
    ) {
        if (sessionGen.get() != gen) return
        val doc = overlayDoc ?: return
        var idx = clipIndex
        var prev = previousClip

        while (idx in doc.clips.indices) {
            val clip = doc.clips[idx]
            val targetPosMs = explicitPositionMs?.takeIf { idx == clipIndex } ?: clip.clipBeginMs
            val audioPath = clip.audioPath

            if (audioPath.isNullOrBlank()) {
                val nextPlayable = nextCandidateInDirection(doc.clips, idx, navigationDirection)
                recordFallback(
                    MediaOverlayFallbackEvent(
                        clipIndex = idx,
                        audioPath = null,
                        reason = "SMIL clip has no audio source",
                        recoveredBySkipping = nextPlayable != null,
                    )
                )
                if (nextPlayable != null) {
                    idx = nextPlayable
                    prev = null
                    continue
                }
                if (navigationDirection < 0) {
                    restoreRetainedPlayerAfterFailedPrevious(gen)
                } else {
                    stopWithFallbackError("Media Overlay audio missing; switch to synthesized TTS mode.")
                }
                return
            }

            val attempt = playbackAttemptSeq.incrementAndGet()
            val expectedCacheFile = expectedCachedAudioFile(audioPath)
            val contiguousSameFile = prev != null &&
                explicitPositionMs == null &&
                prev.audioPath == audioPath &&
                prev.clipEndMs != null &&
                kotlin.math.abs(clip.clipBeginMs - prev.clipEndMs) <= CONTIGUOUS_TOLERANCE_MS &&
                synchronized(playerLock) {
                    mediaPlayer != null &&
                        expectedCacheFile != null &&
                        loadedAudioFilePath == expectedCacheFile.absolutePath
                }

            if (contiguousSameFile) {
                val ok = synchronized(playerLock) {
                    val mp = mediaPlayer
                    if (mp != null) {
                        try {
                            pendingAsyncLoad = null
                            bindPlaybackListenersLocked(mp, gen, attempt, idx, audioPath)
                            applySpeedLocked(mp, currentSpeed)
                            if (startPlaying && !pausedFlag.get() && !waitingForFocus.get() && !mp.isPlaying) { mp.start(); actuallyPlayingFlag.set(true) }
                            true
                        } catch (_: Exception) {
                            false
                        }
                    } else false
                }
                if (ok) {
                    finalizeClipActivation(clip, idx, targetPosMs, gen, attempt, startPlaying)
                    return
                }
            }

            // Fast synchronous path when the exact resolved audio file is already loaded in mediaPlayer.
            val canReuseLoadedPlayer = synchronized(playerLock) {
                mediaPlayer != null &&
                    expectedCacheFile != null &&
                    loadedAudioFilePath == expectedCacheFile.absolutePath
            }
            if (canReuseLoadedPlayer) {
                val ok = seekExistingPlayerLocked(audioPath, targetPosMs, gen, attempt, idx, startPlaying)
                if (ok) {
                    synchronized(playerLock) { pendingAsyncLoad = null }
                    finalizeClipActivation(clip, idx, targetPosMs, gen, attempt, startPlaying)
                    return
                }
            }

            // Offload uncached extraction and new MediaPlayer preparation off the main thread
            // without holding playerLock across I/O.
            cancelActivePoll()
            val requestedIdx = idx
            val requestedClip = clip
            synchronized(playerLock) {
                // On forward/auto-advance transitions, retire any outgoing player immediately so
                // audio never plays past clipEnd while the replacement loads (R693).
                // On Previous, retain the current player and position until a replacement succeeds (R807).
                if (navigationDirection >= 0) {
                    releasePlayerLocked()
                }
                pendingAsyncLoad = PendingAsyncLoad(
                    gen = gen,
                    attempt = attempt,
                    clipIndex = requestedIdx,
                    positionMs = targetPosMs,
                    navigationDirection = navigationDirection,
                )
            }
            val isStale = {
                sessionGen.get() != gen || playbackAttemptSeq.get() != attempt || !playingFlag.get()
            }
            val publishOnMain: (() -> Unit) -> Unit = if (ioExecutor != null) {
                { block -> mainPoster.post(Runnable { block() }) }
            } else {
                { block -> block() }
            }
            val clearPendingIfCurrent = {
                synchronized(playerLock) {
                    if (pendingAsyncLoad?.attempt == attempt && pendingAsyncLoad?.gen == gen) {
                        pendingAsyncLoad = null
                    }
                }
            }
            val prepareTask = Runnable {
                if (isStale()) return@Runnable
                val extracted = extractAudioFromEpub(audioPath, isCancelled = isStale)
                if (isStale()) return@Runnable
                if (extracted == null) {
                    publishOnMain {
                        if (isStale()) return@publishOnMain
                        clearPendingIfCurrent()
                        handleClipLoadFailure(
                            doc = doc,
                            failedIdx = requestedIdx,
                            audioPath = audioPath,
                            reason = "Missing or unreadable audio entry: $audioPath",
                            terminalMessage = "Media Overlay audio missing ($audioPath); switch to synthesized TTS mode.",
                            gen = gen,
                            startPlaying = !pausedFlag.get() && !waitingForFocus.get(),
                            navigationDirection = navigationDirection,
                        )
                    }
                    return@Runnable
                }
                val prepared = try {
                    createAudioPlayer(extracted, audioPath)
                } catch (e: Exception) {
                    runCatching { Log.w(TAG, "Failed to prepare Media Overlay audio: $audioPath", e) }
                    null
                }
                if (isStale()) {
                    runCatching { prepared?.release() }
                    return@Runnable
                }
                publishOnMain {
                    if (isStale()) {
                        runCatching { prepared?.release() }
                        return@publishOnMain
                    }
                    if (prepared == null) {
                        clearPendingIfCurrent()
                        handleClipLoadFailure(
                            doc = doc,
                            failedIdx = requestedIdx,
                            audioPath = audioPath,
                            reason = "Invalid or unplayable audio stream: $audioPath",
                            terminalMessage = "Media Overlay audio could not be decoded ($audioPath); switch to synthesized TTS mode.",
                            gen = gen,
                            startPlaying = !pausedFlag.get() && !waitingForFocus.get(),
                            navigationDirection = navigationDirection,
                        )
                        return@publishOnMain
                    }
                    var startedOnInstall = false
                    val installed = installPreparedPlayer(
                        prepared = prepared,
                        audioFile = extracted,
                        audioEntryPath = audioPath,
                        seekPosMs = targetPosMs,
                        gen = gen,
                        attempt = attempt,
                        clipIndex = requestedIdx,
                        onResolvedStart = { startedOnInstall = it },
                    )
                    if (!installed) {
                        if (isStale()) return@publishOnMain
                        clearPendingIfCurrent()
                        handleClipLoadFailure(
                            doc = doc,
                            failedIdx = requestedIdx,
                            audioPath = audioPath,
                            reason = "Invalid or unplayable audio stream: $audioPath",
                            terminalMessage = "Media Overlay audio could not be decoded ($audioPath); switch to synthesized TTS mode.",
                            gen = gen,
                            startPlaying = !pausedFlag.get() && !waitingForFocus.get(),
                            navigationDirection = navigationDirection,
                        )
                        return@publishOnMain
                    }
                    finalizeClipActivation(requestedClip, requestedIdx, targetPosMs, gen, attempt, startedOnInstall)
                }
            }
            if (ioExecutor != null) {
                ioExecutor.execute(prepareTask)
            } else {
                prepareTask.run()
            }
            return
        }

        // No playable clips left in chapter
        cancelActivePoll()
        playingFlag.set(false)
        pausedFlag.set(false)
        synchronized(playerLock) { pendingAsyncLoad = null }
        releasePlayerLocked()
        listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Chapter finished")
        listener?.onChapterFinished()
    }

    private fun bindPlaybackListenersLocked(
        mp: OverlayAudioPlayer,
        gen: Long,
        attempt: Long,
        clipIndex: Int,
        audioEntryPath: String?,
    ) {
        mp.setOnCompletionListener {
            if (sessionGen.get() == gen &&
                playbackAttemptSeq.get() == attempt &&
                playingFlag.get() &&
                !pausedFlag.get() &&
                !waitingForFocus.get()
            ) {
                val finishedIdx = activeClipIdx.get()
                val finishedClip = overlayDoc?.clips?.getOrNull(finishedIdx)
                if (finishedClip != null) {
                    mainPoster.post {
                        advanceAfterClip(finishedIdx, finishedClip, gen = gen, expectedAttempt = attempt)
                    }
                }
            }
        }
        mp.setOnErrorListener { what, extra ->
            runCatching { Log.w(TAG, "MediaPlayer error what=$what extra=$extra on $audioEntryPath") }
            mainPoster.post {
                handleAsyncPlayerError(mp, gen, attempt, clipIndex, audioEntryPath, what, extra)
            }
            true
        }
    }

    private fun handleAsyncPlayerError(
        failedPlayer: OverlayAudioPlayer,
        gen: Long,
        attempt: Long,
        failedClipIdx: Int,
        audioPath: String?,
        what: Int,
        extra: Int,
    ) {
        if (sessionGen.get() != gen || !playingFlag.get()) return
        val isActivePlayer = synchronized(playerLock) { mediaPlayer === failedPlayer }
        if (!isActivePlayer) return
        if (!playbackAttemptSeq.compareAndSet(attempt, attempt + 1L)) return

        cancelActivePoll()
        synchronized(playerLock) { pendingAsyncLoad = null }
        releasePlayerLocked()

        val doc = overlayDoc
        val wasPaused = pausedFlag.get()
        val nextPlayable = if (!wasPaused && doc != null) {
            EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, failedClipIdx + 1, skipNotesEnabled)
        } else {
            null
        }
        recordFallback(
            MediaOverlayFallbackEvent(
                clipIndex = failedClipIdx,
                audioPath = audioPath,
                reason = "MediaPlayer decode error ($what/$extra): ${audioPath.orEmpty()}",
                recoveredBySkipping = nextPlayable != null,
            )
        )
        if (nextPlayable != null) {
            playClipAt(nextPlayable, explicitPositionMs = null, gen = gen, previousClip = null, startPlaying = true)
        } else {
            stopWithFallbackError("Media Overlay audio playback error (${audioPath.orEmpty()}); switch to synthesized TTS mode.")
        }
    }

    private fun finalizeClipActivation(
        clip: MediaOverlayClip,
        idx: Int,
        targetPosMs: Long,
        gen: Long,
        attempt: Long,
        startPlaying: Boolean,
    ) {
        activeClipIdx.set(idx)
        lastReportedAudioPosMs = targetPosMs
        persistResumeCheckpoint(targetPosMs)
        emitActiveClip(clip, targetPosMs)

        cancelActivePoll()
        if (startPlaying && !pausedFlag.get() && !waitingForFocus.get()) {
            schedulePoll(gen, attempt)
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Playing Media Overlay")
        } else {
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = true, statusText = "Paused")
        }
    }

    private fun restoreRetainedPlayerAfterFailedPrevious(gen: Long) {
        val restoredAttempt: Long? = synchronized(playerLock) {
            pendingAsyncLoad = null
            val mp = mediaPlayer ?: return@synchronized null
            val attempt = playbackAttemptSeq.incrementAndGet()
            val idx = activeClipIdx.get()
            val clipAudio = overlayDoc?.clips?.getOrNull(idx)?.audioPath
            bindPlaybackListenersLocked(mp, gen, attempt, idx, clipAudio)
            val shouldPlay = !pausedFlag.get() && !waitingForFocus.get()
            if (shouldPlay) {
                try {
                    if (!mp.isPlaying) mp.start()
                } catch (_: Exception) {
                }
                attempt
            } else {
                null
            }
        }
        if (restoredAttempt != null) {
            schedulePoll(gen, restoredAttempt)
        }
    }

    private fun handleClipLoadFailure(
        doc: MediaOverlayDocument,
        failedIdx: Int,
        audioPath: String,
        reason: String,
        terminalMessage: String,
        gen: Long,
        startPlaying: Boolean,
        navigationDirection: Int = 1,
    ) {
        if (sessionGen.get() != gen || !playingFlag.get()) return
        val nextPlayable = nextCandidateInDirection(doc.clips, failedIdx, navigationDirection)
        recordFallback(
            MediaOverlayFallbackEvent(
                clipIndex = failedIdx,
                audioPath = audioPath,
                reason = reason,
                recoveredBySkipping = nextPlayable != null,
            )
        )
        if (nextPlayable != null) {
            playClipAt(
                nextPlayable,
                explicitPositionMs = null,
                gen = gen,
                previousClip = null,
                startPlaying = startPlaying && !pausedFlag.get() && !waitingForFocus.get(),
                navigationDirection = navigationDirection,
            )
        } else if (navigationDirection < 0) {
            restoreRetainedPlayerAfterFailedPrevious(gen)
        } else {
            stopWithFallbackError(terminalMessage)
        }
    }

    private fun seekExistingPlayerLocked(
        audioEntryPath: String,
        seekPosMs: Long,
        gen: Long,
        attempt: Long,
        clipIndex: Int,
        startPlaying: Boolean,
    ): Boolean = synchronized(playerLock) {
        val mp = mediaPlayer ?: return false
        try {
            bindPlaybackListenersLocked(mp, gen, attempt, clipIndex, audioEntryPath)
            val durMs = mp.durationMs.coerceAtLeast(0L)
            val clampedSeek = if (durMs > 0L) seekPosMs.coerceIn(0L, (durMs - 1L).coerceAtLeast(0L)) else seekPosMs.coerceAtLeast(0L)
            mp.seekToMs(clampedSeek)
            applySpeedLocked(mp, currentSpeed)
            if (startPlaying && !pausedFlag.get() && !waitingForFocus.get()) {
                if (!mp.isPlaying) { mp.start(); actuallyPlayingFlag.set(true) }
            } else {
                if (mp.isPlaying) { mp.pause(); actuallyPlayingFlag.set(false) }
            }
            true
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed to seek Media Overlay audio: $audioEntryPath", e) }
            releasePlayerLocked()
            false
        }
    }

    private fun installPreparedPlayer(
        prepared: OverlayAudioPlayer,
        audioFile: File,
        audioEntryPath: String,
        seekPosMs: Long,
        gen: Long,
        attempt: Long,
        clipIndex: Int,
        onResolvedStart: (Boolean) -> Unit,
    ): Boolean = synchronized(playerLock) {
        if (sessionGen.get() != gen || playbackAttemptSeq.get() != attempt || !playingFlag.get()) {
            runCatching { prepared.release() }
            return false
        }
        try {
            if (pendingAsyncLoad?.attempt == attempt && pendingAsyncLoad?.gen == gen) {
                pendingAsyncLoad = null
            }
            releasePlayerLocked()
            mediaPlayer = prepared
            loadedAudioFilePath = audioFile.absolutePath
            bindPlaybackListenersLocked(prepared, gen, attempt, clipIndex, audioEntryPath)
            val durMs = prepared.durationMs.coerceAtLeast(0L)
            val clampedSeek = if (durMs > 0L) seekPosMs.coerceIn(0L, (durMs - 1L).coerceAtLeast(0L)) else seekPosMs.coerceAtLeast(0L)
            prepared.seekToMs(clampedSeek)
            applySpeedLocked(prepared, currentSpeed)
            val shouldStart = !pausedFlag.get() && !waitingForFocus.get()
            if (shouldStart) {
                if (!prepared.isPlaying) { prepared.start(); actuallyPlayingFlag.set(true) }
            } else {
                if (prepared.isPlaying) { prepared.pause(); actuallyPlayingFlag.set(false) }
            }
            onResolvedStart(shouldStart)
            true
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed to install Media Overlay audio: $audioEntryPath", e) }
            releasePlayerLocked()
            false
        }
    }

    private fun createAudioPlayer(audioFile: File, audioEntryPath: String): OverlayAudioPlayer? {
        playerFactory?.let { return it(audioFile, audioEntryPath) }
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(audioFile.absolutePath)
            prepare()
            setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra on $audioEntryPath")
                true
            }
        }
        return object : OverlayAudioPlayer {
            override val isPlaying: Boolean get() = mp.isPlaying
            override val currentPositionMs: Long get() = mp.currentPosition.toLong()
            override val durationMs: Long get() = mp.duration.toLong()
            override fun seekToMs(positionMs: Long) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    mp.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST)
                } else {
                    mp.seekTo(positionMs.toInt())
                }
            }
            override fun setSpeed(speed: Float, keepPaused: Boolean) {
                val wasPlaying = mp.isPlaying
                val params = mp.playbackParams
                params.speed = speed.coerceIn(0.5f, 2.5f)
                mp.playbackParams = params
                if (!wasPlaying && keepPaused && mp.isPlaying) {
                    mp.pause()
                actuallyPlayingFlag.set(false)
                    actuallyPlayingFlag.set(false)
                }
            }
            override fun start() {
                mp.start()
                actuallyPlayingFlag.set(true)
            }
            override fun pause() {
                mp.pause()
                actuallyPlayingFlag.set(false)
            }
            override fun setOnCompletionListener(listener: (() -> Unit)?) {
                if (listener == null) {
                    mp.setOnCompletionListener(null)
                } else {
                    mp.setOnCompletionListener { listener() }
                }
            }
            override fun setOnErrorListener(listener: ((what: Int, extra: Int) -> Boolean)?) {
                if (listener == null) {
                    mp.setOnErrorListener(null)
                } else {
                    mp.setOnErrorListener { _, what, extra -> listener(what, extra) }
                }
            }
            override fun release() {
                try {
                    mp.reset()
                    mp.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun applySpeedLocked(mp: OverlayAudioPlayer?, speed: Float): Boolean {
        if (mp == null) return false
        return try {
            mp.setSpeed(speed.coerceIn(0.5f, 2.5f), keepPaused = pausedFlag.get())
            true
        } catch (e: Exception) {
            try {
                Log.w(TAG, "Failed to apply MediaPlayer speed=$speed", e)
            } catch (_: RuntimeException) {
            }
            false
        }
    }

    private fun releasePlayerLocked() {
        synchronized(playerLock) {
            try {
                mediaPlayer?.setOnCompletionListener(null)
                mediaPlayer?.setOnErrorListener(null)
                mediaPlayer?.release()
            } catch (_: Exception) {
            }
            actuallyPlayingFlag.set(false)
            mediaPlayer = null
            loadedAudioFilePath = null
        }
    }

    private fun expectedCachedAudioFile(audioEntryPath: String): File? {
        val file = epubFile ?: return null
        audioExtractor?.let { return it(file, audioEntryPath) }
        if (!file.exists()) return null
        val norm = audioEntryPath.replace('\\', '/').trimStart('/')
        if (!isSafeEpubAudioEntryPath(norm)) return null
        val cacheDir = File(requireNotNull(appContext).cacheDir, "media_overlay_audio/${sanitizePathSegment(bookId)}")
        val ext = norm.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }.take(8)
        val digest = sha256HexStatic("$norm:${file.lastModified()}:${file.length()}").take(20)
        return File(cacheDir, if (ext.isNotEmpty()) "$digest.$ext" else digest)
    }

    private fun extractAudioFromEpub(audioEntryPath: String, isCancelled: () -> Boolean = { false }): File? {
        val file = epubFile ?: return null
        audioExtractor?.let { return it(file, audioEntryPath) }
        val cacheDir = File(requireNotNull(appContext).cacheDir, "media_overlay_audio/${sanitizePathSegment(bookId)}")
        return extractAudioEntryFromZip(file, audioEntryPath, cacheDir, isCancelled = isCancelled)
    }

    private fun emitActiveClip(clip: MediaOverlayClip, audioPosMs: Long) {
        val doc = overlayDoc ?: return
        val chapter = parsedChapter
        val target = chapter?.let {
            EpubMediaOverlayParser.resolveClipInChapter(
                clip = clip,
                chapter = it,
                currentSpineIndex = doc.spineIndex,
                currentSpineHref = doc.spineHref,
            )
        }
        val total = EpubMediaOverlayParser.computePlayableDurationMs(doc, skipNotesEnabled).coerceAtLeast(1L)
        val chapterPos = EpubMediaOverlayParser.computeChapterPositionMs(
            clips = doc.clips,
            clipIndex = clip.index,
            audioPositionMs = audioPosMs,
            skipNotes = skipNotesEnabled,
        ).coerceIn(0L, total)
        listener?.onActiveClipChanged(clip, target, chapterPos, total)
    }

    private fun persistResumeCheckpoint(audioPosMs: Long) {
        val doc = overlayDoc ?: return
        val idx = activeClipIdx.get()
        if (bookId.isNotBlank() && idx in doc.clips.indices) {
            resumePersistence.save(bookId, doc.spineIndex, idx, audioPosMs)
        }
    }

    private fun recordFallback(event: MediaOverlayFallbackEvent) {
        synchronized(fallbackHistory) { fallbackHistory.add(event) }
        listener?.onMissingAudioFallback(event)
    }

    private fun stopWithFallbackError(message: String) {
        cancelActivePoll()
        playingFlag.set(false)
        pausedFlag.set(false)
        synchronized(playerLock) { pendingAsyncLoad = null }
        releasePlayerLocked()
        listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Fallback")
        listener?.onError(message)
    }

    private fun sanitizePathSegment(raw: String): String =
        raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "book" }.take(64)

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    companion object {
        fun clearBookCache(context: Context, bookId: String) {
            if (bookId.isBlank()) return
            val safeId = bookId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val cacheDir = File(context.cacheDir, "media_overlay_audio/$safeId")
            runCatching { if (cacheDir.exists()) cacheDir.deleteRecursively() }
            runCatching {
                val prefs = context.applicationContext.getSharedPreferences("holos_media_overlay_resume", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                var changed = false
                for (key in prefs.all.keys) {
                    if (key == bookId || key.startsWith("${bookId}_") || key.startsWith("$bookId:")) {
                        editor.remove(key)
                        changed = true
                    }
                }
                if (changed) editor.apply()
            }
        }

        private const val TAG = "MediaOverlayPlayer"
        private const val POLL_INTERVAL_MS = 30L
        private const val CLIP_END_TOLERANCE_MS = 25L
        private const val CONTIGUOUS_TOLERANCE_MS = 60L

        internal fun isSafeEpubAudioEntryPath(rawPath: String): Boolean {
            val norm = rawPath.replace('\\', '/').trimStart('/')
            if (norm.isEmpty()) return false
            val segments = norm.split('/')
            return segments.none { it.isEmpty() || it == "." || it == ".." }
        }

        internal fun extractAudioEntryFromZip(
            epubFile: File,
            audioEntryPath: String,
            cacheDir: File,
            isCancelled: () -> Boolean = { false },
        ): File? {
            if (!epubFile.exists() || isCancelled()) return null
            val norm = audioEntryPath.replace('\\', '/').trimStart('/')
            if (!isSafeEpubAudioEntryPath(norm)) return null
            cacheDir.mkdirs()
            val ext = norm.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }.take(8)
            val digest = sha256HexStatic("$norm:${epubFile.lastModified()}:${epubFile.length()}").take(20)
            val outFile = File(cacheDir, if (ext.isNotEmpty()) "$digest.$ext" else digest)
            if (outFile.exists() && outFile.length() > 0L) return outFile

            return try {
                ZipFile(epubFile).use { zip ->
                    val entry = zip.getEntry(norm) ?: run {
                        val caseMatches = zip.entries().asSequence()
                            .filter { !it.isDirectory && it.name.equals(norm, ignoreCase = true) }
                            .take(2)
                            .toList()
                        if (caseMatches.size == 1) caseMatches.first() else null
                    } ?: return null
                    if (entry.isDirectory) return null
                    val tmp = File(cacheDir, "${outFile.name}.${Thread.currentThread().id}.tmp")
                    var totalBytes = 0L
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (isCancelled()) {
                                    tmp.delete()
                                    return null
                                }
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                totalBytes += n
                            }
                        }
                    }
                    if (isCancelled() || totalBytes <= 0L) {
                        tmp.delete()
                        return null
                    }
                    if (!tmp.renameTo(outFile)) {
                        tmp.copyTo(outFile, overwrite = true)
                        tmp.delete()
                    }
                    outFile
                }
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "Failed to extract Media Overlay audio $norm", e) }
                null
            }
        }

        private fun sha256HexStatic(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) sb.append(String.format("%02x", b))
            return sb.toString()
        }
    }
}
