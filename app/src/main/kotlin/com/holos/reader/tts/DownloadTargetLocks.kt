package com.holos.reader.tts

import java.util.concurrent.ConcurrentHashMap

/** Retain a path's monitor until both its owner and every waiting writer have left. */
internal class DownloadTargetLocks {
    private class Entry {
        val monitor = Any()
        var users = 0
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    fun <T> withLock(key: String, block: () -> T): T {
        val entry = checkNotNull(entries.compute(key) { _, current ->
            (current ?: Entry()).apply { users++ }
        })
        try {
            return synchronized(entry.monitor) { block() }
        } finally {
            entries.compute(key) { _, current ->
                check(current === entry)
                entry.users--
                entry.takeIf { it.users > 0 }
            }
        }
    }
}
