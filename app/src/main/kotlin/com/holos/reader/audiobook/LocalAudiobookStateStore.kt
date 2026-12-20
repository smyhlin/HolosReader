package com.holos.reader.audiobook

import android.content.Context

/**
 * Offline persistence for local authored audiobook playback state (#214).
 *
 * Stored separately from TTS preferences and `offline_chapters/` caches so authored
 * audiobook timestamps never collide with generated narration frames or TTS settings.
 */
class LocalAudiobookStateStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(bookId: String): AudiobookPlaybackState? {
        val posKey = "pos_$bookId"
        if (!prefs.contains(posKey)) return null
        val globalPos = prefs.getLong(posKey, 0L).coerceAtLeast(0L)
        val chIdx = prefs.getInt("ch_$bookId", 0).coerceAtLeast(0)
        val trackIdx = prefs.getInt("trk_$bookId", 0).coerceAtLeast(0)
        val trackLocalMs = if (prefs.contains("trk_pos_$bookId")) {
            prefs.getLong("trk_pos_$bookId", 0L).coerceAtLeast(0L)
        } else {
            -1L
        }
        val speed = prefs.getFloat("spd_$bookId", 1.0f).coerceIn(MIN_SPEED, MAX_SPEED)
        val updatedAt = prefs.getLong("ts_$bookId", 0L)
        val completed = prefs.getBoolean("done_$bookId", false)
        return AudiobookPlaybackState(
            bookId = bookId,
            globalPositionMs = globalPos,
            chapterIndex = chIdx,
            trackIndex = trackIdx,
            playbackSpeed = speed,
            updatedAtMs = updatedAt,
            trackLocalMs = trackLocalMs,
            completed = completed,
        )
    }

    fun save(state: AudiobookPlaybackState, syncCommit: Boolean = false) {
        val editor = prefs.edit()
            .putLong("pos_${state.bookId}", state.globalPositionMs.coerceAtLeast(0L))
            .putInt("ch_${state.bookId}", state.chapterIndex.coerceAtLeast(0))
            .putInt("trk_${state.bookId}", state.trackIndex.coerceAtLeast(0))
            .putFloat("spd_${state.bookId}", state.playbackSpeed.coerceIn(MIN_SPEED, MAX_SPEED))
            .putLong("ts_${state.bookId}", if (state.updatedAtMs > 0L) state.updatedAtMs else System.currentTimeMillis())
            .putBoolean("done_${state.bookId}", state.completed)
        if (state.trackLocalMs >= 0L) {
            editor.putLong("trk_pos_${state.bookId}", state.trackLocalMs)
        }
        if (syncCommit) editor.commit() else editor.apply()
    }

    fun clear(bookId: String) {
        prefs.edit()
            .remove("pos_$bookId")
            .remove("done_$bookId")
            .remove("ch_$bookId")
            .remove("trk_$bookId")
            .remove("trk_pos_$bookId")
            .remove("spd_$bookId")
            .remove("ts_$bookId")
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "holos_local_audiobooks"
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.5f
    }
}
