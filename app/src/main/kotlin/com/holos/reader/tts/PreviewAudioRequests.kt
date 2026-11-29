package com.holos.reader.tts

import java.util.concurrent.atomic.AtomicBoolean

/** One internal audio preview at a time, with no automatic resumption of the book. */
internal class PreviewAudioRequests(private val pauseBook: () -> Unit) {
    class Request(private val onCancelled: (Request) -> Unit) {
        val cancelled = AtomicBoolean(false)
        private var stopAudio: (() -> Unit)? = null

        @Synchronized
        fun startAudio(start: () -> Unit, stop: () -> Unit): Boolean {
            if (cancelled.get()) return false
            stopAudio = stop
            start()
            return true
        }

        @Synchronized
        fun releaseAudio(release: () -> Unit) {
            stopAudio = null
            release()
        }

        fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            synchronized(this) { stopAudio?.invoke() }
            onCancelled(this)
        }
    }

    private var active: Request? = null

    @Volatile
    var automaticPlaybackAllowed: Boolean = true
        private set

    fun begin(onCancelled: (Request) -> Unit = {}): Request {
        val request = Request(onCancelled)
        val previous = synchronized(this) {
            automaticPlaybackAllowed = false
            active.also { active = request }
        }
        previous?.cancel()
        pauseBook()
        return request
    }

    fun finish(request: Request) {
        synchronized(this) { if (active === request) active = null }
    }

    fun cancel(request: Request) {
        finish(request)
        request.cancel()
    }

    fun bookPlaybackRequested() {
        val request = synchronized(this) {
            automaticPlaybackAllowed = true
            active.also { active = null }
        }
        request?.cancel()
    }
}

internal val internalPreviewAudio = PreviewAudioRequests {
    ReaderAudioService.activeController?.pauseIfPlaying(immediate = true)
}
