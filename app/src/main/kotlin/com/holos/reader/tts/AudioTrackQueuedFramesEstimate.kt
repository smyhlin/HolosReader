package com.holos.reader.tts

/** AudioTrack exposes a wrapping unsigned 32-bit head; implausible/reset readings return unknown. */
internal fun audioTrackQueuedFramesEstimate(writtenFrames: Long, playbackHead: Int): Long {
    if (writtenFrames < 0) return -1L
    val unsignedMask = 0xFFFF_FFFFL
    val head = playbackHead.toLong() and unsignedMask
    val pending = (writtenFrames - head) and unsignedMask
    return if (pending <= writtenFrames && pending < 0x8000_0000L) pending else -1L
}

/** Accumulates forward movement of a single AudioTrack head across the unsigned wrap. */
internal class AudioTrackFramePosition {
    private var previous: Long = 0
    private var frames: Long = 0

    fun update(rawHead: Int): Long {
        val head = rawHead.toLong() and 0xFFFF_FFFFL
        val forward = (head - previous) and 0xFFFF_FFFFL
        if (forward < 0x8000_0000L) {
            previous = head
            frames += forward
        }
        return frames
    }
}
