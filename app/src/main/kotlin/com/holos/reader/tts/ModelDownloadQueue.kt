package com.holos.reader.tts

internal enum class DownloadRequestResult { STARTED, QUEUED, DUPLICATE, FAILED }
internal enum class AddonDownloadState { AVAILABLE, QUEUED, DOWNLOADING, INSTALLED }

/** In-memory queue owned by the download service's main thread. */
internal class ModelDownloadQueue<T : Any>(private val keyOf: (T) -> String) {
    private val waiting = LinkedHashMap<String, T>()
    var active: T? = null
        private set
    val pending: List<T> get() = waiting.values.toList()

    fun offer(request: T): DownloadRequestResult {
        val key = keyOf(request)
        if (active?.let(keyOf) == key || key in waiting) return DownloadRequestResult.DUPLICATE
        if (active == null) {
            active = request
            return DownloadRequestResult.STARTED
        }
        waiting[key] = request
        return DownloadRequestResult.QUEUED
    }

    fun addonDownloadState(matches: (T) -> Boolean, isInstalled: () -> Boolean): AddonDownloadState = when {
        active?.let(matches) == true -> AddonDownloadState.DOWNLOADING
        waiting.values.any(matches) -> AddonDownloadState.QUEUED
        isInstalled() -> AddonDownloadState.INSTALLED
        else -> AddonDownloadState.AVAILABLE
    }

    fun remove(key: String): Boolean = waiting.remove(key) != null

    fun finish(request: T, canContinue: Boolean): T? {
        if (active !== request) return null
        if (!canContinue) waiting.clear()
        val iterator = waiting.values.iterator()
        active = if (iterator.hasNext()) iterator.next().also { iterator.remove() } else null
        return active
    }
}
