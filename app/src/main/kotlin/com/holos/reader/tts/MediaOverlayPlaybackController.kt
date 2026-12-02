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
class MediaOverlayPlaybackController(context: Context) : ReaderPlaybackController, AutoCloseable {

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

    private val appContext = context.applicationContext
    private val resumeStore = MediaOverlayResumeStore(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playerLock = Any()

    private var mediaPlayer: MediaPlayer? = null
    private var loadedAudioPath: String? = null
    private var epubFile: File? = null
    private var bookId: String = ""
    private var overlayDoc: MediaOverlayDocument? = null
    private var parsedChapter: ParsedChapter? = null

    private val playingFlag = AtomicBoolean(false)
    private val pausedFlag = AtomicBoolean(false)
    private val waitingForFocus = AtomicBoolean(false)
    private val sessionGen = AtomicLong(0L)
    private val activeClipIdx = AtomicInteger(-1)
    private val noteReturnStack = ArrayDeque<NoteReturnPoint>()
    private val fallbackHistory = ArrayList<MediaOverlayFallbackEvent>()

    @Volatile
    private var currentSpeed: Float = 1.0f

    @Volatile
    private var skipNotesEnabled: Boolean = true

    @Volatile
    private var pendingStartOffsetMs: Long = 0L

    @Volatile
    private var lastReportedAudioPosMs: Long = 0L

    @Volatile
    private var listener: Listener? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!playingFlag.get() || pausedFlag.get() || waitingForFocus.get()) return
            val doc = overlayDoc ?: return
            val idx = activeClipIdx.get()
            val clip = doc.clips.getOrNull(idx) ?: return
            val posMs = currentAudioPositionMs()
            lastReportedAudioPosMs = posMs

            val endMs = clip.clipEndMs
            if (endMs != null && posMs >= endMs - CLIP_END_TOLERANCE_MS) {
                advanceAfterClip(idx, clip)
                return
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun setListener(l: Listener?) {
        listener = l
    }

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

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.5f)
        currentSpeed = clamped
        synchronized(playerLock) {
            applySpeedLocked(mediaPlayer, clamped)
        }
    }

    fun currentAudioPositionMs(): Long = synchronized(playerLock) {
        val mp = mediaPlayer ?: return lastReportedAudioPosMs
        try {
            mp.currentPosition.toLong().coerceAtLeast(0L)
        } catch (_: Exception) {
            lastReportedAudioPosMs
        }
    }

    fun currentChapterTimingMs(): Pair<Long, Long> {
        val doc = overlayDoc ?: return 0L to 0L
        val total = doc.estimatedTotalDurationMs.coerceAtLeast(1L)
        val idx = activeClipIdx.get().coerceAtLeast(0)
        val pos = EpubMediaOverlayParser.computeChapterPositionMs(
            clips = doc.clips,
            clipIndex = idx,
            audioPositionMs = currentAudioPositionMs(),
            skipNotes = skipNotesEnabled,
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
                ?: doc.clips.indices.firstOrNull()
                ?: return 0L
        }

        val gen = sessionGen.incrementAndGet()
        playingFlag.set(true)
        pausedFlag.set(false)
        waitingForFocus.set(requireFocusGrant)
        activeClipIdx.set(resolvedStartIdx)
        val startClip = doc.clips[resolvedStartIdx]
        pendingStartOffsetMs = initialAudioPositionMs?.coerceAtLeast(startClip.clipBeginMs) ?: startClip.clipBeginMs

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
            val idx = activeClipIdx.get().coerceAtLeast(0)
            playClipAt(idx, explicitPositionMs = pendingStartOffsetMs, gen = generation)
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
        mainHandler.removeCallbacks(pollRunnable)
        val posMs = synchronized(playerLock) {
            val mp = mediaPlayer
            val p = try {
                mp?.currentPosition?.toLong()?.coerceAtLeast(0L) ?: lastReportedAudioPosMs
            } catch (_: Exception) {
                lastReportedAudioPosMs
            }
            try {
                if (mp?.isPlaying == true) mp.pause()
            } catch (_: Exception) {
            }
            p
        }
        lastReportedAudioPosMs = posMs
        persistResumeCheckpoint(posMs)
        listener?.onPlaybackStateChanged(isPlaying = true, isPaused = true, statusText = "Paused")
    }

    override fun resumeIfPaused(): Boolean {
        if (!playingFlag.get() || !pausedFlag.get()) return false
        pausedFlag.set(false)
        val started = synchronized(playerLock) {
            val mp = mediaPlayer
            if (mp != null) {
                try {
                    applySpeedLocked(mp, currentSpeed)
                    mp.start()
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "MediaOverlay resume failed", e)
                    false
                }
            } else {
                false
            }
        }
        if (started) {
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
            listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Playing Media Overlay")
        } else {
            val idx = activeClipIdx.get().coerceAtLeast(0)
            playClipAt(idx, explicitPositionMs = lastReportedAudioPosMs, gen = sessionGen.get())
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
    fun seekToClip(clipIndex: Int, audioPositionMs: Long? = null, allowSkippable: Boolean = true): Boolean {
        val doc = overlayDoc ?: return false
        if (clipIndex !in doc.clips.indices) return false
        val targetIdx = if (allowSkippable) {
            clipIndex
        } else {
            EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, clipIndex, skipNotesEnabled) ?: return false
        }
        val clip = doc.clips[targetIdx]
        val posMs = audioPositionMs?.coerceAtLeast(clip.clipBeginMs) ?: clip.clipBeginMs
        val gen = sessionGen.get()
        if (!playingFlag.get()) {
            activeClipIdx.set(targetIdx)
            lastReportedAudioPosMs = posMs
            persistResumeCheckpoint(posMs)
            emitActiveClip(clip, posMs)
            return true
        }
        playClipAt(targetIdx, explicitPositionMs = posMs, gen = gen, startPlaying = !pausedFlag.get())
        return true
    }

    /**
     * Seeks by chapter timeline fraction `0f..1f` (used by background MediaSession `onSeekTo`).
     */
    fun seekToFraction(fraction: Float): Boolean {
        val doc = overlayDoc ?: return false
        val total = doc.estimatedTotalDurationMs.coerceAtLeast(1L)
        val targetChapterMs = (total * fraction.coerceIn(0f, 1f)).toLong()
        return seekToChapterPositionMs(targetChapterMs)
    }

    /**
     * Seeks by aggregate chapter millisecond timestamp.
     */
    fun seekToChapterPositionMs(chapterPositionMs: Long): Boolean {
        val doc = overlayDoc ?: return false
        val (clip, withinMs) = EpubMediaOverlayParser.findClipAtChapterPositionMs(
            clips = doc.clips,
            chapterPositionMs = chapterPositionMs,
            skipNotes = skipNotesEnabled,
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
        val target = if (delta >= 0) {
            EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, cur + delta.coerceAtLeast(1), skipNotesEnabled)
        } else {
            EpubMediaOverlayParser.previousPlayableClipIndex(doc.clips, cur, skipNotesEnabled)
        } ?: return false
        return seekToClip(target, allowSkippable = true)
    }

    override fun stop() {
        stopInternal(clearReturnStack = true, notifyState = true)
    }

    override fun close() {
        stopInternal(clearReturnStack = true, notifyState = false)
    }

    private fun stopInternal(clearReturnStack: Boolean, notifyState: Boolean) {
        if (playingFlag.get()) {
            persistResumeCheckpoint(currentAudioPositionMs())
        }
        sessionGen.incrementAndGet()
        playingFlag.set(false)
        pausedFlag.set(false)
        waitingForFocus.set(false)
        mainHandler.removeCallbacks(pollRunnable)
        if (clearReturnStack) noteReturnStack.clear()
        releasePlayerLocked()
        if (notifyState) {
            listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Stopped")
        }
    }

    private fun advanceAfterClip(finishedIdx: Int, finishedClip: MediaOverlayClip) {
        val doc = overlayDoc ?: return
        val gen = sessionGen.get()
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
            mainHandler.removeCallbacks(pollRunnable)
            playingFlag.set(false)
            pausedFlag.set(false)
            releasePlayerLocked()
            listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Chapter finished")
            listener?.onChapterFinished()
        }
    }

    private fun playClipAt(
        clipIndex: Int,
        explicitPositionMs: Long?,
        gen: Long,
        previousClip: MediaOverlayClip? = null,
        startPlaying: Boolean = true,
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
                val nextPlayable = EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, idx + 1, skipNotesEnabled)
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
                stopWithFallbackError("Media Overlay audio missing; switch to synthesized TTS mode.")
                return
            }

            val cachedAudio = extractAudioFromEpub(audioPath)
            if (cachedAudio == null) {
                val nextPlayable = EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, idx + 1, skipNotesEnabled)
                recordFallback(
                    MediaOverlayFallbackEvent(
                        clipIndex = idx,
                        audioPath = audioPath,
                        reason = "Missing or unreadable audio entry: $audioPath",
                        recoveredBySkipping = nextPlayable != null,
                    )
                )
                if (nextPlayable != null) {
                    idx = nextPlayable
                    prev = null
                    continue
                }
                stopWithFallbackError("Media Overlay audio missing ($audioPath); switch to synthesized TTS mode.")
                return
            }

            val contiguousSameFile = prev != null &&
                explicitPositionMs == null &&
                prev.audioPath.equals(audioPath, ignoreCase = true) &&
                loadedAudioPath.equals(audioPath, ignoreCase = true) &&
                prev.clipEndMs != null &&
                kotlin.math.abs(clip.clipBeginMs - prev.clipEndMs) <= CONTIGUOUS_TOLERANCE_MS &&
                synchronized(playerLock) { mediaPlayer != null }

            val prepareOk = if (contiguousSameFile) {
                synchronized(playerLock) {
                    val mp = mediaPlayer
                    if (mp != null) {
                        try {
                            applySpeedLocked(mp, currentSpeed)
                            if (startPlaying && !mp.isPlaying) mp.start()
                            true
                        } catch (_: Exception) {
                            false
                        }
                    } else false
                }
            } else {
                prepareAndSeekAudio(cachedAudio, audioPath, targetPosMs, gen, startPlaying)
            }

            if (!prepareOk) {
                val nextPlayable = EpubMediaOverlayParser.nextPlayableClipIndex(doc.clips, idx + 1, skipNotesEnabled)
                recordFallback(
                    MediaOverlayFallbackEvent(
                        clipIndex = idx,
                        audioPath = audioPath,
                        reason = "Invalid or unplayable audio stream: $audioPath",
                        recoveredBySkipping = nextPlayable != null,
                    )
                )
                if (nextPlayable != null) {
                    idx = nextPlayable
                    prev = null
                    continue
                }
                stopWithFallbackError("Media Overlay audio could not be decoded ($audioPath); switch to synthesized TTS mode.")
                return
            }

            activeClipIdx.set(idx)
            lastReportedAudioPosMs = targetPosMs
            persistResumeCheckpoint(targetPosMs)
            emitActiveClip(clip, targetPosMs)

            mainHandler.removeCallbacks(pollRunnable)
            if (startPlaying && !pausedFlag.get()) {
                mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
                listener?.onPlaybackStateChanged(isPlaying = true, isPaused = false, statusText = "Playing Media Overlay")
            } else {
                listener?.onPlaybackStateChanged(isPlaying = true, isPaused = true, statusText = "Paused")
            }
            return
        }

        // No playable clips left in chapter
        mainHandler.removeCallbacks(pollRunnable)
        playingFlag.set(false)
        pausedFlag.set(false)
        releasePlayerLocked()
        listener?.onPlaybackStateChanged(isPlaying = false, isPaused = false, statusText = "Chapter finished")
        listener?.onChapterFinished()
    }

    private fun prepareAndSeekAudio(
        audioFile: File,
        audioEntryPath: String,
        seekPosMs: Long,
        gen: Long,
        startPlaying: Boolean,
    ): Boolean = synchronized(playerLock) {
        try {
            val reuseSame = loadedAudioPath.equals(audioEntryPath, ignoreCase = true) && mediaPlayer != null
            val mp = if (reuseSame) {
                mediaPlayer!!
            } else {
                releasePlayerLocked()
                MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(audioFile.absolutePath)
                    prepare()
                    setOnCompletionListener {
                        if (sessionGen.get() == gen && playingFlag.get() && !pausedFlag.get()) {
                            val finishedIdx = activeClipIdx.get()
                            val finishedClip = overlayDoc?.clips?.getOrNull(finishedIdx)
                            if (finishedClip != null) {
                                mainHandler.post {
                                    if (sessionGen.get() == gen && playingFlag.get() && !pausedFlag.get()) {
                                        advanceAfterClip(finishedIdx, finishedClip)
                                    }
                                }
                            }
                        }
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "MediaPlayer error what=$what extra=$extra on $audioEntryPath")
                        true
                    }
                }.also {
                    mediaPlayer = it
                    loadedAudioPath = audioEntryPath
                }
            }

            val durMs = mp.duration.toLong().coerceAtLeast(0L)
            val clampedSeek = if (durMs > 0L) seekPosMs.coerceIn(0L, (durMs - 1L).coerceAtLeast(0L)) else seekPosMs.coerceAtLeast(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.seekTo(clampedSeek, MediaPlayer.SEEK_CLOSEST)
            } else {
                mp.seekTo(clampedSeek.toInt())
            }
            applySpeedLocked(mp, currentSpeed)
            if (startPlaying) {
                if (!mp.isPlaying) mp.start()
            } else {
                if (mp.isPlaying) mp.pause()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare Media Overlay audio: $audioEntryPath", e)
            releasePlayerLocked()
            false
        }
    }

    private fun applySpeedLocked(mp: MediaPlayer?, speed: Float) {
        if (mp == null) return
        try {
            val wasPlaying = mp.isPlaying
            val params = mp.playbackParams
            params.speed = speed.coerceIn(0.5f, 2.5f)
            mp.playbackParams = params
            // On some Android builds, setting playbackParams while paused auto-starts playback.
            if (!wasPlaying && pausedFlag.get() && mp.isPlaying) {
                mp.pause()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to apply MediaPlayer speed=$speed", e)
        }
    }

    private fun releasePlayerLocked() {
        synchronized(playerLock) {
            try {
                mediaPlayer?.reset()
                mediaPlayer?.release()
            } catch (_: Exception) {
            }
            mediaPlayer = null
            loadedAudioPath = null
        }
    }

    private fun extractAudioFromEpub(audioEntryPath: String): File? {
        val file = epubFile ?: return null
        if (!file.exists()) return null
        val norm = audioEntryPath.replace('\\', '/').trimStart('/')
        if (norm.isEmpty() || norm.contains("..")) return null
        val cacheDir = File(appContext.cacheDir, "media_overlay_audio/${sanitizePathSegment(bookId)}")
        cacheDir.mkdirs()
        val ext = norm.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }.take(8)
        val digest = sha256Hex("$norm:${file.lastModified()}:${file.length()}").take(20)
        val outFile = File(cacheDir, if (ext.isNotEmpty()) "$digest.$ext" else digest)
        if (outFile.exists() && outFile.length() > 0L) return outFile

        return try {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry(norm)
                    ?: zip.entries().asSequence().firstOrNull { it.name.equals(norm, ignoreCase = true) }
                    ?: return null
                if (entry.isDirectory) return null
                val tmp = File(cacheDir, "${outFile.name}.tmp")
                var totalBytes = 0L
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            totalBytes += n
                        }
                    }
                }
                if (totalBytes <= 0L) {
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
            Log.w(TAG, "Failed to extract Media Overlay audio $norm", e)
            null
        }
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
        val total = doc.estimatedTotalDurationMs.coerceAtLeast(1L)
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
            resumeStore.save(bookId, doc.spineIndex, idx, audioPosMs)
        }
    }

    private fun recordFallback(event: MediaOverlayFallbackEvent) {
        synchronized(fallbackHistory) { fallbackHistory.add(event) }
        listener?.onMissingAudioFallback(event)
    }

    private fun stopWithFallbackError(message: String) {
        mainHandler.removeCallbacks(pollRunnable)
        playingFlag.set(false)
        pausedFlag.set(false)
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
        private const val TAG = "MediaOverlayPlayer"
        private const val POLL_INTERVAL_MS = 30L
        private const val CLIP_END_TOLERANCE_MS = 25L
        private const val CONTIGUOUS_TOLERANCE_MS = 60L
    }
}
