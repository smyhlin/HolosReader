package com.holos.reader.remote

import android.content.Context

/** Credentials are separate from the displayed origin and excluded from system backup. */
internal class ReaderServerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)

    class Endpoint(val origin: ReaderOrigin, val token: String?)

    fun configured(): Endpoint? {
        val snapshot = prefs.all
        val raw = snapshot["origin"] as? String ?: return null
        val origin = runCatching { ReaderOrigin.parse(raw) }.getOrNull() ?: return null
        return Endpoint(origin, snapshot["token"] as? String)
    }

    fun save(endpoint: Endpoint) {
        prefs.edit().putString("origin", endpoint.origin.address).putString("token", endpoint.token).apply()
    }

    fun remove() {
        prefs.edit().clear().apply()
    }
}
