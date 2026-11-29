package com.holos.reader.remote

import android.content.Context

/** Credentials are separate from the displayed origin and excluded from system backup. */
internal class ReaderServerSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE)

    class Endpoint(val origin: ReaderOrigin, val token: String?, val confirmedPlainLan: Boolean = false)
    data class VerifiedVoice(val name: String, val sampleRate: Int)
    class Overview(val endpoint: Endpoint, val isActive: Boolean, val voice: VerifiedVoice?, val voiceCatalog: ReaderVerifiedVoiceCatalog?)

    fun configured(): Endpoint? = endpoint(prefs.all)

    fun matchesSavedEndpoint(expected: Endpoint?): Boolean = sameEndpoint(configured(), expected)

    fun overview(): Overview? {
        val snapshot = prefs.all
        val endpoint = endpoint(snapshot) ?: return null
        val voice = (snapshot["verified_voice"] as? String)?.let { name ->
            (snapshot["verified_sample_rate"] as? Int)?.let { verifiedVoice(name, it) }
        }
        return Overview(endpoint, snapshot["narration_origin"] == endpoint.origin.address, voice,
            ReaderVerifiedVoiceCatalog.decode(snapshot["verified_adaptive"] as? String))
    }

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

    fun save(endpoint: Endpoint) = save(endpoint, null, null)

    /** Commit only capabilities-verified settings and only if the draft's saved endpoint still exists. */
    fun saveTested(endpoint: Endpoint, capabilities: ReaderCapabilities, replacing: Endpoint?): Boolean {
        val voice = capabilities.live
        if (!voice.acceptsPreparedText || !matchesSavedEndpoint(replacing)) return false
        val adaptive = capabilities.adaptive?.choices()?.let { catalog ->
            catalog.voices.filter { entry ->
                val sample = catalog.plan(List(3) { entry.id })
                sample != null && runCatching {
                    sample.verify(capabilities, offline = false); sample.verify(capabilities, offline = true)
                }.isSuccess
            }.takeIf { it.isNotEmpty() }?.let { ReaderVerifiedVoiceCatalog(it, catalog.offlineRecipe) }
        }
        save(endpoint, verifiedVoice(voice.voice, voice.sampleRate), adaptive)
        return true
    }

    private fun save(endpoint: Endpoint, voice: VerifiedVoice?, adaptive: ReaderVerifiedVoiceCatalog?) {
        require(!endpoint.origin.isPrivateLanHttp || endpoint.confirmedPlainLan)
        val previous = configured()
        prefs.edit()
            .putString("origin", endpoint.origin.address)
            .putString("token", endpoint.token)
            .putString("plaintext_lan_origin", endpoint.origin.address.takeIf { endpoint.confirmedPlainLan && endpoint.origin.isPrivateLanHttp })
            .putString("verified_voice", voice?.name)
            .putString("verified_adaptive", adaptive?.encode())
            .apply {
                if (voice != null) putInt("verified_sample_rate", voice.sampleRate) else remove("verified_sample_rate")
                if (previous?.origin?.address != endpoint.origin.address || previous?.token != endpoint.token) {
                    remove("narration_origin")
                    remove("single_remote_voice")
                    remove("adaptive_remote_requested")
                    remove("adaptive_remote_approved_plan")
                }
            }
            .apply()
    }

    fun enableNarration(expected: Endpoint): Boolean {
        val current = configured() ?: return false
        if (!sameEndpoint(current, expected)) return false
        prefs.edit().putString("narration_origin", current.origin.address).apply()
        return true
    }

    fun disableNarration() {
        prefs.edit().remove("narration_origin").remove("single_remote_voice")
            .remove("adaptive_remote_requested").remove("adaptive_remote_approved_plan").apply()
    }

    fun disableNarrationIfAllowed(expected: Endpoint): Boolean {
        if (!isAllowed(expected)) return false
        disableNarration()
        return true
    }

    fun chooseSingleVoice(expected: Endpoint): Boolean {
        if (!isAllowed(expected)) return false
        prefs.edit().putBoolean("single_remote_voice", true)
            .remove("adaptive_remote_requested").remove("adaptive_remote_approved_plan").apply()
        return true
    }

    fun singleVoiceWasChosen(expected: Endpoint): Boolean =
        isAllowed(expected) && prefs.getBoolean("single_remote_voice", false)

    fun adaptiveVoiceWasRequested(expected: Endpoint): Boolean =
        isAllowed(expected) && prefs.getBoolean("adaptive_remote_requested", false)

    fun chooseRemoteVoicePlan(expected: Endpoint, candidate: ReaderAdaptivePlan): Boolean {
        if (!isAllowed(expected) || overview()?.voiceCatalog?.plan(candidate.voiceIds) != candidate) return false
        prefs.edit().remove("single_remote_voice").putBoolean("adaptive_remote_requested", true)
            .putString("adaptive_remote_approved_plan", candidate.encode()).apply()
        return true
    }

    fun remoteVoicePlan(expected: Endpoint): ReaderAdaptivePlan? {
        if (!adaptiveVoiceWasRequested(expected)) return null
        val approved = ReaderAdaptivePlan.decode(prefs.getString("adaptive_remote_approved_plan", null)) ?: return null
        return approved.takeIf { overview()?.voiceCatalog?.plan(it.voiceIds) == it }
    }

    fun remove() {
        prefs.edit().clear().apply()
    }

    fun removeExpected(expected: Endpoint): Boolean {
        if (!sameEndpoint(configured(), expected)) return false
        remove()
        return true
    }

    private fun sameEndpoint(first: Endpoint?, second: Endpoint?): Boolean =
        first?.origin?.address == second?.origin?.address && first?.token == second?.token &&
            first?.confirmedPlainLan == second?.confirmedPlainLan

    private fun verifiedVoice(name: String, sampleRate: Int): VerifiedVoice? {
        val clean = name.filter { !Character.isISOControl(it) && Character.getType(it) != Character.FORMAT.toInt() }
            .trim().take(80)
        return if (clean.isBlank() || sampleRate !in 8_000..96_000) null else VerifiedVoice(clean, sampleRate)
    }

    private fun endpoint(snapshot: Map<String, *>): Endpoint? {
        val raw = snapshot["origin"] as? String ?: return null
        val origin = runCatching { ReaderOrigin.parseStored(raw) }.getOrNull() ?: return null
        val confirmedPlainLan = origin.isPrivateLanHttp && snapshot["plaintext_lan_origin"] == origin.address
        if (origin.isPrivateLanHttp && !confirmedPlainLan) return null
        return Endpoint(origin, snapshot["token"] as? String, confirmedPlainLan)
    }
}
