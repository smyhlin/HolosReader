package com.holos.reader.remote

import android.content.Context

/** Credentials are separate from the displayed origin and excluded from system backup. */
internal class ReaderServerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)

    class Endpoint(val origin: ReaderOrigin, val token: String?, val confirmedPlainLan: Boolean = false)

    fun configured(): Endpoint? = endpoint(prefs.all)

    fun endpointForTest(
        origin: ReaderOrigin, replacementToken: String?, removeSavedToken: Boolean, confirmedPlainLan: Boolean = false,
    ): Endpoint {
        require(!origin.isPrivateLanHttp || confirmedPlainLan)
        val token = when {
            removeSavedToken -> null
            replacementToken != null -> replacementToken
            else -> configured()?.takeIf { it.origin.address == origin.address }?.token
        }
        return Endpoint(origin, token, confirmedPlainLan && origin.isPrivateLanHttp)
    }

    fun forNarration(): Endpoint? {
        val snapshot = prefs.all
        val endpoint = endpoint(snapshot) ?: return null
        return endpoint.takeIf { snapshot["narration_origin"] == endpoint.origin.address }
    }

    fun isAllowed(endpoint: Endpoint): Boolean {
        val snapshot = prefs.all
        return snapshot["origin"] == endpoint.origin.address && snapshot["narration_origin"] == endpoint.origin.address &&
            snapshot["token"] == endpoint.token && (!endpoint.origin.isPrivateLanHttp ||
            endpoint.confirmedPlainLan && snapshot["plaintext_lan_origin"] == endpoint.origin.address)
    }

    fun save(endpoint: Endpoint) {
        require(!endpoint.origin.isPrivateLanHttp || endpoint.confirmedPlainLan)
        val previous = configured()
        prefs.edit()
            .putString("origin", endpoint.origin.address)
            .putString("token", endpoint.token)
            .putString("plaintext_lan_origin", endpoint.origin.address.takeIf { endpoint.confirmedPlainLan && endpoint.origin.isPrivateLanHttp })
            .apply {
                if (previous?.origin?.address != endpoint.origin.address || previous?.token != endpoint.token) {
                    remove("narration_origin")
                }
            }
            .apply()
    }

    fun enableNarration(expected: Endpoint): Boolean {
        val current = configured() ?: return false
        if (current.origin.address != expected.origin.address || current.token != expected.token) return false
        prefs.edit().putString("narration_origin", current.origin.address).apply()
        return true
    }

    fun disableNarration() {
        prefs.edit().remove("narration_origin").apply()
    }

    fun remove() {
        prefs.edit().clear().apply()
    }

    private fun endpoint(snapshot: Map<String, *>): Endpoint? {
        val raw = snapshot["origin"] as? String ?: return null
        val origin = runCatching { ReaderOrigin.parseStored(raw) }.getOrNull() ?: return null
        val confirmedPlainLan = origin.isPrivateLanHttp && snapshot["plaintext_lan_origin"] == origin.address
        if (origin.isPrivateLanHttp && !confirmedPlainLan) return null
        return Endpoint(origin, snapshot["token"] as? String, confirmedPlainLan)
    }
}
