package com.holos.reader.tts

import com.holos.reader.tts.ModelDownloadService.Status

/** Main-thread delivery of retained transfer state and transient installation events. */
internal class ModelDownloadEvents {
    private data class Observer(val refreshInstalled: (Status) -> Unit, val showSuccess: (Status) -> Boolean)

    private val observers = LinkedHashMap<(Status?) -> Unit, Observer>()
    var status: Status? = null
        private set
    var installedRevision: Long = 0
        private set

    fun observe(listener: (Status?) -> Unit, refreshInstalled: (Status) -> Unit, showSuccess: (Status) -> Boolean) {
        observers[listener] = Observer(refreshInstalled, showSuccess)
        listener(status)
    }

    fun remove(listener: (Status?) -> Unit) {
        observers.remove(listener)
    }

    fun publish(value: Status?) {
        status = value
        observers.keys.toList().forEach { it(value) }
    }

    /** True if a foreground observer presented this completion. */
    fun finish(result: Status): Boolean {
        if (result.failed || result.cancelled) {
            publish(result)
            return false
        }
        installedRevision++
        publish(null)
        val currentObservers = observers.values.toList()
        currentObservers.forEach { it.refreshInstalled(result) }
        return currentObservers.any { it.showSuccess(result) }
    }
}
