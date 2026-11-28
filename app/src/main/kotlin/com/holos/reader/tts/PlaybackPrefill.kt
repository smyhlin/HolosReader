package com.holos.reader.tts

/** Ordered PCM and block boundaries collected before AudioTrack starts or resumes. */
internal class PlaybackPrefill<T>(private val sampleRate: Int, targetMs: Int) {
    private val targetFrames = sampleRate * targetMs / 1000
    private val lowWaterFrames = sampleRate * 80 / 1000
    private val pending = ArrayList<T>(8)
    val packets: List<T> get() = pending

    var frames: Int = 0
        private set
    val ready: Boolean get() = frames >= targetFrames

    fun add(packet: T, pcmFrames: Int = 0) {
        pending += packet
        frames += pcmFrames
    }

    fun clear() {
        pending.clear()
        frames = 0
    }

    fun trackNearEmpty(writtenFrames: Long, playedFrames: Long): Boolean =
        playedFrames in 0..writtenFrames && writtenFrames - playedFrames <= lowWaterFrames
}
