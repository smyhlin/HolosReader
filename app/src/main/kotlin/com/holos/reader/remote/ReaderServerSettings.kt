package com.holos.reader.remote

import android.content.Context
import android.content.SharedPreferences

/** Credentials are separate from the displayed origin and excluded from system backup. */
internal class ReaderServerSettings internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("reader_server", Context.MODE_PRIVATE))

    class Endpoint(val origin: ReaderOrigin, val token: String?, val confirmedPlainLan: Boolean = false)
    data class VerifiedVoice(val name: String, val sampleRate: Int)
    data class VerifiedOfflineVoice(val name: String, val recipe: String, val sampleRate: Int)
    class Overview(val endpoint: Endpoint, val isActive: Boolean, val voice: VerifiedVoice?,
        val voiceCatalog: ReaderVerifiedVoiceCatalog?, val flashSr: ReaderFlashSrProfile?,
        val flashVoiceCatalog: ReaderVerifiedVoiceCatalog?, val emotion: ReaderEmotionProfile?,
        val emotionPrimary: String?, val contextualStress: ReaderContextualStressProfile?,
        val mixedVoices: ReaderVerifiedVoiceCatalog?, val mixedFlashVoices: ReaderVerifiedVoiceCatalog?,
        val voiceEnrollment: ReaderVoiceEnrollment?,
        val sync: ReaderSyncCapability? = null,
        val isSyncActive: Boolean = false,
        val narrationControls: ReaderNarrationControlsCapability? = null,
        val flashNarrationControls: ReaderNarrationControlsCapability? = null,
        val narrationControlsByProfile: Map<String, ReaderNarrationControlsCapability> = emptyMap(),
        val offlineVoice: VerifiedOfflineVoice? = null)

    /** The only part of a pending WAV selection that may survive Activity recreation. */
    data class VoiceEnrollmentSelection(
        val originAddress: String,
        val epoch: Long,
        val capability: ReaderVoiceEnrollment,
    ) {
        private val capabilityRecord = capability.encode()

        fun encode(): String = "$epoch\n$originAddress\n$capabilityRecord"

        fun matchesCapability(record: String?): Boolean = record == capabilityRecord

        companion object {
            fun decode(raw: String?): VoiceEnrollmentSelection? {
                val fields = raw?.split('\n', limit = 3) ?: return null
                if (fields.size != 3) return null
                val epoch = fields[0].toLongOrNull()?.takeIf { it >= 0L } ?: return null
                val origin = fields[1].takeIf(String::isNotEmpty) ?: return null
                val capability = ReaderVoiceEnrollment.decode(fields[2]) ?: return null
                return VoiceEnrollmentSelection(origin, epoch, capability)
            }
        }
    }

    fun configured(): Endpoint? = endpoint(prefs.all)

    fun matchesSavedEndpoint(expected: Endpoint?): Boolean = sameEndpoint(configured(), expected)

    fun watchNarrationEndpoint(expected: Endpoint, onChange: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            if (!isAllowed(expected)) onChange()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (!isAllowed(expected)) onChange()
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun overview(): Overview? {
        val snapshot = prefs.all
        val endpoint = endpoint(snapshot) ?: return null
        val sync = ReaderSyncCapability.decode(snapshot["verified_sync"] as? String)
        val voice = (snapshot["verified_voice"] as? String)?.let { name ->
            (snapshot["verified_sample_rate"] as? Int)?.let { verifiedVoice(name, it) }
        }
        val offlineVoice = (snapshot["verified_offline_voice"] as? String)?.takeIf { it.isNotBlank() }?.let { name ->
            val recipe = (snapshot["verified_offline_recipe"] as? String)?.takeIf { it.isNotBlank() } ?: return@let null
            val rate = (snapshot["verified_offline_sample_rate"] as? Int)?.takeIf { it in 8_000..96_000 } ?: return@let null
            VerifiedOfflineVoice(name, recipe, rate)
        }
        return Overview(endpoint, snapshot["narration_origin"] == endpoint.origin.address, voice,
            ReaderVerifiedVoiceCatalog.decode(snapshot["verified_adaptive"] as? String),
            ReaderFlashSrProfile.decode(snapshot["verified_flashsr"] as? String),
            ReaderVerifiedVoiceCatalog.decode(snapshot["verified_adaptive_flashsr"] as? String),
            decodeEmotionProfile(snapshot["verified_emotion"] as? String),
            snapshot["verified_emotion_primary"] as? String,
            ReaderContextualStressProfile.decode(snapshot["verified_contextual_stress"] as? String),
            ReaderVerifiedVoiceCatalog.decode(snapshot["verified_mixed_adaptive"] as? String),
            ReaderVerifiedVoiceCatalog.decode(snapshot["verified_mixed_flash"] as? String),
            ReaderVoiceEnrollment.decode(snapshot["verified_voice_enrollment"] as? String),
            sync,
            !endpoint.token.isNullOrBlank() && snapshot["sync_origin"] == endpoint.origin.address &&
                syncApprovalMatches(snapshot, sync),
            ReaderNarrationControlsCapability.decode(snapshot["verified_narration_controls"] as? String),
            ReaderNarrationControlsCapability.decode(snapshot["verified_flash_narration_controls"] as? String),
            decodeNarrationControlsMap(snapshot["verified_live_narration_controls_by_profile"] as? String),
            offlineVoice)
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

    fun forNarration(): Endpoint? = narrationEndpoint(prefs.all)

    private fun narrationEndpoint(snapshot: Map<String, *>): Endpoint? {
        val endpoint = endpoint(snapshot) ?: return null
        return endpoint.takeIf { snapshot["narration_origin"] == endpoint.origin.address }
    }

    fun selectVoiceEnrollment(expected: Endpoint, capability: ReaderVoiceEnrollment): VoiceEnrollmentSelection? {
        val snapshot = prefs.all
        val current = narrationEndpoint(snapshot) ?: return null
        if (!sameEndpoint(current, expected) || current.origin.isPrivateLanHttp || current.token.isNullOrBlank() ||
            snapshot["verified_voice_enrollment"] != capability.encode()
        ) return null
        return VoiceEnrollmentSelection(current.origin.address, configEpoch(snapshot), capability)
    }

    fun resolveVoiceEnrollment(selection: VoiceEnrollmentSelection): Endpoint? =
        matchingVoiceEnrollment(selection)?.let(::endpoint)

    fun isVoiceEnrollmentAllowed(selection: VoiceEnrollmentSelection): Boolean =
        matchingVoiceEnrollment(selection) != null

    private fun matchingVoiceEnrollment(selection: VoiceEnrollmentSelection): Map<String, *>? {
        val snapshot = prefs.all
        return snapshot.takeIf {
            configEpoch(it) == selection.epoch && it["origin"] == selection.originAddress &&
                it["narration_origin"] == selection.originAddress &&
                !(it["token"] as? String).isNullOrBlank() &&
                selection.matchesCapability(it["verified_voice_enrollment"] as? String)
        }
    }

    fun isAllowed(endpoint: Endpoint): Boolean {
        val snapshot = prefs.all
        return snapshot["origin"] == endpoint.origin.address && snapshot["narration_origin"] == endpoint.origin.address &&
            snapshot["token"] == endpoint.token && (!endpoint.origin.isPrivateLanHttp ||
            endpoint.confirmedPlainLan && snapshot["plaintext_lan_origin"] == endpoint.origin.address)
    }

    fun save(endpoint: Endpoint) = synchronized(prefs) {
        save(endpoint, null, null, null, null, null, null, null, previous = prefs.all)
    }

    /** Commit only capabilities-verified settings and only if the draft's saved endpoint still exists. */
    fun beginCatalogRefresh(): Long = synchronized(prefs) {
        (prefs.getLong(CATALOG_MUTATION_GEN, 0L) + 1L).also {
            prefs.edit().putLong(CATALOG_MUTATION_GEN, it).apply()
        }
    }

    fun currentCatalogGeneration(): Long = synchronized(prefs) {
        prefs.getLong(CATALOG_MUTATION_GEN, 0L)
    }

    fun saveTestedIfCurrent(
        endpoint: Endpoint,
        capabilities: ReaderCapabilities,
        replacing: Endpoint?,
        expectedCatalogGen: Long,
    ): Boolean = synchronized(prefs) {
        if (prefs.getLong(CATALOG_MUTATION_GEN, 0L) != expectedCatalogGen) return@synchronized false
        saveTested(endpoint, capabilities, replacing)
    }

    fun saveTested(endpoint: Endpoint, capabilities: ReaderCapabilities, replacing: Endpoint?): Boolean {
        val voice = capabilities.live
        if (!voice.acceptsPreparedText) return false
        val adaptive = capabilities.adaptive?.choices()?.let { catalog ->
            catalog.voices.filter { entry ->
                val sample = catalog.plan(List(3) { entry.id })
                sample != null && runCatching {
                    sample.verify(capabilities, offline = false)
                    if (sample.supportsOffline) sample.verify(capabilities, offline = true)
                }.isSuccess
            }.takeIf { it.isNotEmpty() }?.let { ReaderVerifiedVoiceCatalog(it, catalog.offlineRecipe) }
        }
        val combined = capabilities.adaptiveFlashSr?.choices()?.let { catalog ->
            catalog.voices.filter { entry ->
                adaptive?.plan(List(3) { entry.id }) != null && catalog.plan(List(3) { entry.id })?.let { plan ->
                    runCatching {
                        val profile = ReaderFlashSrProfile.fromCombined(plan)
                        profile.verify(capabilities, offline = false)
                        if (profile.supportsOffline) profile.verify(capabilities, offline = true)
                    }.isSuccess
                } == true
            }.takeIf { it.isNotEmpty() }?.let { ReaderVerifiedVoiceCatalog(it, catalog.offlineRecipe) }
        }
        val emotion = capabilities.emotion.takeIf { !endpoint.origin.isPrivateLanHttp && !endpoint.token.isNullOrBlank() }
        val emotionPrimary = emotion?.let { profile ->
            voice.voice.takeIf { id ->
                val offline = capabilities.offline?.voice
                val recipe = profile.voices[id]
                recipe != null && recipe == voice.recipe && voice.sampleRate == EMOTION_LAB_RATE &&
                    offline != null && offline.voice == id && offline.recipe == recipe &&
                    offline.sampleRate == EMOTION_LAB_RATE && offline.acceptsPreparedText
            }
        }
        val defaultControls = voice.narrationControls
        val flashControls = capabilities.flashSr?.liveDescriptor(capabilities)?.narrationControls
        val perProfileControls = collectLiveNarrationControls(capabilities)
        val flashSr = capabilities.flashSr?.takeIf {
            runCatching {
                it.verify(capabilities, offline = false)
                if (it.supportsOffline) it.verify(capabilities, offline = true)
            }.isSuccess
        }
        val mixedVoices = capabilities.mixedVoices?.choices()
        val mixedFlashVoices = capabilities.mixedFlashVoices?.choices()
        val offlineVoice = capabilities.offline?.voice?.let { VerifiedOfflineVoice(it.voice, it.recipe, it.sampleRate) }
        return synchronized(prefs) {
            val previous = prefs.all
            if (!sameEndpoint(this.endpoint(previous), replacing)) return@synchronized false
            save(endpoint, verifiedVoice(voice.voice, voice.sampleRate), adaptive, flashSr, combined, emotion,
                emotionPrimary, capabilities.contextualStress, mixedVoices, mixedFlashVoices,
                capabilities.voiceEnrollment.takeIf { !endpoint.origin.isPrivateLanHttp && !endpoint.token.isNullOrBlank() },
                capabilities.sync.takeIf { endpoint.token != null },
                defaultControls, flashControls, perProfileControls, offlineVoice, previous)
            prefs.edit().putLong(CATALOG_MUTATION_GEN, (previous[CATALOG_MUTATION_GEN] as? Long ?: 0L) + 1L).apply()
            true
        }
    }

    private fun save(
        endpoint: Endpoint, voice: VerifiedVoice?, adaptive: ReaderVerifiedVoiceCatalog?, flashSr: ReaderFlashSrProfile?,
        adaptiveFlashSr: ReaderVerifiedVoiceCatalog?, emotion: ReaderEmotionProfile?, emotionPrimary: String?,
        contextualStress: ReaderContextualStressProfile?,
        mixedVoices: ReaderVerifiedVoiceCatalog? = null, mixedFlashVoices: ReaderVerifiedVoiceCatalog? = null,
        voiceEnrollment: ReaderVoiceEnrollment? = null,
        sync: ReaderSyncCapability? = null,
        narrationControls: ReaderNarrationControlsCapability? = null,
        flashNarrationControls: ReaderNarrationControlsCapability? = null,
        narrationControlsByProfile: Map<String, ReaderNarrationControlsCapability> = emptyMap(),
        offlineVoice: VerifiedOfflineVoice? = null,
        previous: Map<String, *>,
    ) {
        require(!endpoint.origin.isPrivateLanHttp || endpoint.confirmedPlainLan)
        val endpointChanged = !sameEndpoint(this.endpoint(previous), endpoint)
        val enrollment = voiceEnrollment?.encode()
        prefs.edit()
            .putString("origin", endpoint.origin.address)
            .putString("token", endpoint.token)
            .putString("plaintext_lan_origin", endpoint.origin.address.takeIf { endpoint.confirmedPlainLan && endpoint.origin.isPrivateLanHttp })
            .putString("verified_voice", voice?.name)
            .putString("verified_offline_voice", offlineVoice?.name)
            .putString("verified_offline_recipe", offlineVoice?.recipe)
            .putString("verified_adaptive", adaptive?.encode())
            .putString("verified_flashsr", flashSr?.encode())
            .putString("verified_adaptive_flashsr", adaptiveFlashSr?.encode())
            .putString("verified_emotion", emotion?.approvalIdentity())
            .putString("verified_emotion_primary", emotionPrimary)
            .putString("verified_contextual_stress", contextualStress?.encode())
            .putString("verified_mixed_adaptive", mixedVoices?.encode())
            .putString("verified_mixed_flash", mixedFlashVoices?.encode())
            .putString("verified_voice_enrollment", enrollment)
            .putString("verified_sync", sync?.encode())
            .putString("verified_narration_controls", narrationControls?.encode())
            .putString("verified_flash_narration_controls", flashNarrationControls?.encode())
            .putString("verified_live_narration_controls_by_profile", encodeNarrationControlsMap(narrationControlsByProfile))
            .remove("verified_narration_controls_by_voice")
            .apply {
                if (voice != null) putInt("verified_sample_rate", voice.sampleRate) else remove("verified_sample_rate")
                if (offlineVoice != null) putInt("verified_offline_sample_rate", offlineVoice.sampleRate) else remove("verified_offline_sample_rate")
                if (endpointChanged || previous["verified_voice_enrollment"] != enrollment) {
                    putLong(CONFIG_EPOCH, Math.incrementExact(configEpoch(previous)))
                }
                if (endpointChanged) {
                    remove("narration_origin")
                    remove("single_remote_voice")
                    remove("adaptive_remote_requested")
                    remove("adaptive_remote_approved_plan")
                    remove("flashsr_remote_approved")
                    remove("emotion_remote_approved")
                    remove("contextual_stress_remote_approved")
                    remove("sync_origin")
                    remove("sync_approved_capability")
                    remove("narration_controls_remote_approved")
                } else if (!syncApprovalMatches(previous, sync)) {
                    remove("sync_origin")
                    remove("sync_approved_capability")
                }
            }
            .apply()
    }

    private fun configEpoch(snapshot: Map<String, *>): Long = snapshot[CONFIG_EPOCH] as? Long ?: 0L

    fun enableSync(expected: Endpoint): Boolean = synchronized(prefs) {
        val snapshot = prefs.all
        val current = endpoint(snapshot) ?: return@synchronized false
        if (!sameEndpoint(current, expected) || current.token.isNullOrBlank()) return@synchronized false
        val capability = snapshot["verified_sync"] as? String ?: return@synchronized false
        if (ReaderSyncCapability.decode(capability) == null) return@synchronized false
        prefs.edit().putString("sync_origin", current.origin.address)
            .putString("sync_approved_capability", capability).commit()
    }

    fun disableSync() {
        synchronized(prefs) {
            prefs.edit().remove("sync_origin").remove("sync_approved_capability").commit()
        }
    }

    fun forSync(): Endpoint? = currentSyncBinding()?.first

    /**
     * R441: Atomically snapshots the currently approved sync destination scope (no credentials)
     * so queued mutations remain bound to the destination authorized when the edit was accepted.
     */
    fun currentSyncBinding(): Pair<Endpoint, String>? {
        val snapshot = prefs.all
        val endpoint = endpoint(snapshot) ?: return null
        if (endpoint.token.isNullOrBlank()) return null
        if (snapshot["sync_origin"] != endpoint.origin.address) return null
        val syncCap = ReaderSyncCapability.decode(snapshot["verified_sync"] as? String) ?: return null
        if (!syncApprovalMatches(snapshot, syncCap)) return null
        val scope = ReaderSyncCoordinator.computeLogScope(endpoint.origin.address, syncCap.ownerScope, syncCap.ownerId)
        return endpoint to scope
    }

    private fun syncApprovalMatches(snapshot: Map<String, *>, current: ReaderSyncCapability?): Boolean {
        if (current == null) return false
        val previous = ReaderSyncCapability.decode(
            (snapshot["sync_approved_capability"] ?: snapshot["verified_sync"]) as? String,
        ) ?: return false
        return current.ownerScope == previous.ownerScope && current.ownerId == previous.ownerId
    }

    fun currentSyncDestinationScope(): String? = currentSyncBinding()?.second

    fun isSyncBindingAllowed(expectedEndpoint: Endpoint, expectedScope: String): Boolean {
        val (activeEndpoint, activeScope) = currentSyncBinding() ?: return false
        return sameEndpoint(activeEndpoint, expectedEndpoint) && activeScope == expectedScope
    }

    fun syncDeviceId(): String {
        val existing = prefs.getString("sync_device_id", null)
        if (!existing.isNullOrBlank()) return existing
        val created = "dev-" + java.util.UUID.randomUUID().toString()
        prefs.edit().putString("sync_device_id", created).commit()
        return created
    }

    fun enableNarration(expected: Endpoint): Boolean = synchronized(prefs) {
        val current = configured() ?: return@synchronized false
        if (!sameEndpoint(current, expected)) return@synchronized false
        prefs.edit().putString("narration_origin", current.origin.address).apply()
        true
    }

    fun disableNarration() = synchronized(prefs) {
        val previous = prefs.all
        prefs.edit().remove("narration_origin").remove("single_remote_voice")
            .remove("adaptive_remote_requested").remove("adaptive_remote_approved_plan").remove("flashsr_remote_approved")
            .remove("emotion_remote_approved").remove("contextual_stress_remote_approved")
            .remove("narration_controls_remote_approved")
            .apply {
                if (previous["narration_origin"] != null) putLong(CONFIG_EPOCH, Math.incrementExact(configEpoch(previous)))
            }
            .apply()
    }

    fun disableNarrationIfAllowed(expected: Endpoint): Boolean = synchronized(prefs) {
        if (!isAllowed(expected)) return@synchronized false
        disableNarration()
        true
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
        if (!isAllowed(expected) || remotePlanFor(candidate.voiceIds) != candidate ||
            !canChooseVoiceWithFlashSr(expected, candidate) || !canChooseVoiceWithEmotion(expected, candidate)) return false
        val previous = prefs.all
        val flash = approvedFlashSr()
        val selectedFlash = if (flash != null) profileFor(overview(), candidate) ?: return false else null
        val written = prefs.edit().remove("single_remote_voice").putBoolean("adaptive_remote_requested", true)
            .putString("adaptive_remote_approved_plan", candidate.encode())
            .putString("flashsr_remote_approved", selectedFlash?.encode())
            .commit()
        if (!written) {
            // SharedPreferences updates memory even if writing to disk fails.
            prefs.edit().apply {
                for (key in listOf("single_remote_voice", "adaptive_remote_requested")) {
                    val value = previous[key] as? Boolean
                    if (value == null) remove(key) else putBoolean(key, value)
                }
                putString("adaptive_remote_approved_plan", previous["adaptive_remote_approved_plan"] as? String)
                putString("flashsr_remote_approved", previous["flashsr_remote_approved"] as? String)
            }.apply()
        }
        return written
    }

    fun verifiedSingleVoiceProfile(expected: Endpoint): ReaderSingleVoiceProfile? {
        if (!isAllowed(expected)) return null
        val offline = overview()?.offlineVoice ?: return null
        return ReaderSingleVoiceProfile(offline.name, offline.recipe, offline.sampleRate)
    }

    data class PrivateCacheSelection(
        val plan: ReaderAdaptivePlan,
        val flash: ReaderFlashSrProfile?,
        val emotion: ReaderEmotionProfile?,
        val stress: ReaderContextualStressProfile?,
        val narrationControl: ReaderNarrationControl? = null,
    )

    /** An exact prior recipe can be used for cache lookup only, even after deletion. */
    fun privateCacheSelection(expected: Endpoint?): PrivateCacheSelection? {
        if (expected == null || !adaptiveVoiceWasRequested(expected)) return null
        val plan = ReaderAdaptivePlan.decode(prefs.getString("adaptive_remote_approved_plan", null)) ?: return null
        if (plan.voiceIds.none(::isPrivateServerVoice) || !isAllowed(expected)) return null
        return PrivateCacheSelection(plan, approvedFlashSr(),
            decodeEmotionProfile(prefs.getString("emotion_remote_approved", null)),
            ReaderContextualStressProfile.decode(prefs.getString("contextual_stress_remote_approved", null)),
            requestedNarrationControl(expected))
    }

    fun remoteVoicePlan(expected: Endpoint): ReaderAdaptivePlan? {
        if (!adaptiveVoiceWasRequested(expected)) return null
        val approved = ReaderAdaptivePlan.decode(prefs.getString("adaptive_remote_approved_plan", null)) ?: return null
        val current = remotePlanFor(approved.voiceIds) ?: return null
        // An endpoint can add a model family without changing any selected voice
        // recipe. Only the aggregate catalog identity changes in that case.
        return current.takeIf { it.copy(offlineRecipe = approved.offlineRecipe) == approved }
    }

    /** Prior approved plan's pre-#230 legacy cache fingerprint when only the aggregate catalog recipe changed. */
    fun legacyAdaptiveFingerprint(expected: Endpoint): String? {
        val current = remoteVoicePlan(expected) ?: return null
        val approved = ReaderAdaptivePlan.decode(prefs.getString("adaptive_remote_approved_plan", null)) ?: return null
        return legacyAdaptiveFingerprintFor(approved, current)
    }

    /** Prior approved combined FlashSR pre-#552 legacy cache key when only the aggregate catalog recipe changed. */
    fun legacyFlashSrCacheKey(expected: Endpoint): String? {
        val current = flashSrFor(expected) ?: return null
        val approved = approvedFlashSr() ?: return null
        return legacyFlashSrCacheKeyFor(approved, current)
    }

    companion object {
        // Part of the same preference transaction as the approved endpoint and enrollment capability.
        private const val CATALOG_MUTATION_GEN = "catalog_mutation_gen"
        const val CONFIG_EPOCH = "credential_generation"

        internal fun legacyAdaptiveFingerprintFor(
            approved: ReaderAdaptivePlan,
            current: ReaderAdaptivePlan,
        ): String? = approved.legacyCacheFingerprint.takeIf {
            current.copy(offlineRecipe = approved.offlineRecipe) == approved && it != current.legacyCacheFingerprint
        }

        internal fun legacyFlashSrCacheKeyFor(
            approved: ReaderFlashSrProfile,
            current: ReaderFlashSrProfile,
        ): String? = approved.legacyCacheKey.takeIf {
            approved.combinedPlan != null && current.sameEffectiveSelection(approved) && it != current.legacyCacheKey
        }
    }

    private fun approvedFlashSr(): ReaderFlashSrProfile? =
        ReaderFlashSrProfile.decode(prefs.getString("flashsr_remote_approved", null))

    fun flashSrWasRequested(expected: Endpoint): Boolean = isAllowed(expected) && approvedFlashSr() != null

    fun remotePlanFor(ids: List<String>): ReaderAdaptivePlan? =
        overview()?.let { it.voiceCatalog?.plan(ids) ?: it.mixedVoices?.plan(ids) }

    fun canChooseVoiceWithFlashSr(expected: Endpoint, candidate: ReaderAdaptivePlan): Boolean {
        if (!isAllowed(expected)) return false
        if (!flashSrWasRequested(expected)) return true
        // This checks a fresh manual choice. A previous recipe may already be stale.
        return profileFor(overview(), candidate) != null
    }

    fun compatibleRoleGroups(expected: Endpoint): List<List<String>> {
        if (!isAllowed(expected)) return emptyList()
        val current = overview() ?: return emptyList()
        val dry = current.voiceCatalog ?: return emptyList()
        val flash = if (flashSrWasRequested(expected)) {
            current.flashVoiceCatalog ?: return emptyList()
        } else null
        return dry.voices.filter { voice ->
            val plan = dry.plan(List(3) { voice.id }) ?: return@filter false
            canChooseVoiceWithFlashSr(expected, plan) && canChooseVoiceWithEmotion(expected, plan)
        }.groupBy { voice -> voice.liveRate to voice.offlineRate }.values.flatMap { group ->
            if (flash == null) listOf(group.map { it.id })
            else group.mapNotNull { voice -> flash.voices.find { it.id == voice.id } }
                .groupBy { voice -> voice.liveRate to voice.offlineRate }.values
                .map { voices -> voices.map { it.id } }
        }.filter { it.size > 1 }
    }

    fun canChooseVoiceWithEmotion(expected: Endpoint, candidate: ReaderAdaptivePlan): Boolean {
        if (!isAllowed(expected)) return false
        if (!emotionWasRequested(expected)) return true
        if (expected.origin.isPrivateLanHttp || expected.token.isNullOrBlank()) return false
        val current = overview() ?: return false
        val profile = current.emotion ?: return false
        val approved = prefs.getString("emotion_remote_approved", null) ?: return false
        // Evaluate against the candidate plan rather than the potentially stale saved plan so
        // refreshing an adaptive role recipe does not deadlock re-approval while Emotion is unchanged.
        if (profile.approvalIdentity() != approved) return false
        if (!profile.paragraphPacing && flashSrWasRequested(expected)) return false
        return profile.acceptsSelection(candidate, current.voice?.name.orEmpty())
    }

    private fun profileFor(current: Overview?, selected: ReaderAdaptivePlan?): ReaderFlashSrProfile? {
        current ?: return null
        current.flashSr?.takeIf { readerFlashCompatible(selected, it) }?.let { return it }
        val ids = selected?.voiceIds ?: return null
        val combined = current.flashVoiceCatalog?.plan(ids) ?: current.mixedFlashVoices?.plan(ids)
            ?.takeIf { ids.any { id -> current.flashVoiceCatalog?.voices?.any { it.id == id } == true } }
        return combined?.let(ReaderFlashSrProfile::fromCombined)
    }

    fun availableFlashSrFor(expected: Endpoint): ReaderFlashSrProfile? {
        if (!isAllowed(expected)) return null
        if (emotionWasRequested(expected) && overview()?.emotion?.paragraphPacing != true) return null
        val selected = remoteVoicePlan(expected)
        if (selected == null && adaptiveVoiceWasRequested(expected)) return null
        return profileFor(overview(), selected)
    }

    fun flashSrFor(expected: Endpoint): ReaderFlashSrProfile? {
        val approved = approvedFlashSr() ?: return null
        // R365: Preserve mixed FlashSR approval on aggregate-only catalog refresh when selected
        // role IDs, per-voice live/offline recipes, rates and addon mode are unchanged.
        return availableFlashSrFor(expected)?.takeIf { it.sameEffectiveSelection(approved) }
    }

    fun setFlashSr(expected: Endpoint, profile: ReaderFlashSrProfile?): Boolean {
        if (!isAllowed(expected) || profile != null && availableFlashSrFor(expected) != profile) return false
        prefs.edit().putString("flashsr_remote_approved", profile?.encode()).apply()
        return true
    }

    fun emotionWasRequested(expected: Endpoint): Boolean =
        isAllowed(expected) && prefs.contains("emotion_remote_approved")

    fun availableEmotionFor(expected: Endpoint): ReaderEmotionProfile? {
        if (!isAllowed(expected) || expected.origin.isPrivateLanHttp || expected.token.isNullOrBlank()) return null
        val current = overview() ?: return null
        val profile = current.emotion ?: return null
        val selected = remoteVoicePlan(expected)
        if (adaptiveVoiceWasRequested(expected) && selected == null) return null
        if (profile.paragraphPacing) return profile
        if (flashSrWasRequested(expected)) return null
        val primary = current.voice?.name.orEmpty()
        val compatible = (selected != null || current.emotionPrimary == primary) &&
            profile.acceptsSelection(selected, primary)
        return profile.takeIf { compatible }
    }

    fun emotionFor(expected: Endpoint): ReaderEmotionProfile? {
        val approved = prefs.getString("emotion_remote_approved", null) ?: return null
        return availableEmotionFor(expected)?.takeIf { it.approvalIdentity() == approved }
    }

    fun needsEmotionChoice(expected: Endpoint?): Boolean =
        expected != null && emotionWasRequested(expected) && emotionFor(expected) == null

    /** A successful fresh capability check invalidated the saved profile; retain explicit intent. */
    fun markEmotionChanged(expected: Endpoint, profile: ReaderEmotionProfile) {
        if (!emotionWasRequested(expected) ||
            prefs.getString("verified_emotion", null) != profile.approvalIdentity()) return
        prefs.edit().remove("verified_emotion").remove("verified_emotion_primary").apply()
    }

    /** A tested server may advertise this option, but advertisement never grants permission. */
    fun setEmotion(expected: Endpoint, profile: ReaderEmotionProfile?): Boolean {
        if (!isAllowed(expected)) return false
        val identity = profile?.approvalIdentity()
        if (identity != null && availableEmotionFor(expected)?.approvalIdentity() != identity) return false
        prefs.edit().putString("emotion_remote_approved", identity).apply()
        return true
    }

    private fun contextualStressWasRequested(expected: Endpoint): Boolean =
        isAllowed(expected) && prefs.contains("contextual_stress_remote_approved")

    fun availableContextualStressFor(expected: Endpoint): ReaderContextualStressProfile? =
        overview()?.contextualStress?.takeIf {
            isAllowed(expected) &&
                !expected.origin.isPrivateLanHttp && !expected.token.isNullOrBlank()
        }

    fun contextualStressFor(expected: Endpoint): ReaderContextualStressProfile? =
        availableContextualStressFor(expected)?.takeIf {
            it.encode() == prefs.getString("contextual_stress_remote_approved", null)
        }

    fun needsContextualStressChoice(expected: Endpoint?): Boolean =
        expected != null && contextualStressWasRequested(expected) && contextualStressFor(expected) == null

    fun contextualStressMatches(expected: Endpoint, selected: ReaderContextualStressProfile?): Boolean =
        contextualStressWasRequested(expected) == (selected != null) && contextualStressFor(expected) == selected

    fun setContextualStress(expected: Endpoint, selected: ReaderContextualStressProfile?): Boolean {
        if (!isAllowed(expected) || selected != null && availableContextualStressFor(expected) != selected) return false
        prefs.edit().putString("contextual_stress_remote_approved", selected?.encode()).apply()
        return true
    }

    fun availableNarrationControlsFor(expected: Endpoint): ReaderNarrationControlsCapability? {
        if (!isAllowed(expected) || emotionFor(expected)?.paragraphPacing == false) return null
        val current = overview() ?: return null
        val selected = remoteVoicePlan(expected)
        if (adaptiveVoiceWasRequested(expected) && selected == null) return null
        val flash = flashSrFor(expected)
        if (flashSrWasRequested(expected) && flash == null) return null
        val plan = if (flash == null) selected else flash.combinedPlan
        if (plan == null) return if (flash == null) current.narrationControls else current.flashNarrationControls

        val candidates = if (flash == null) {
            listOf("adaptive" to current.voiceCatalog, "mixed" to current.mixedVoices)
        } else {
            listOf("adaptive-flash" to current.flashVoiceCatalog, "mixed-flash" to current.mixedFlashVoices)
        }
        // Mirror live catalog selection: exact aggregate recipe first, then live identities for
        // Play-only plans. Never borrow control support from a different catalog or offline mode.
        val profile = (if (plan.supportsOffline) candidates.firstOrNull { (_, it) -> it?.offlineRecipe == plan.offlineRecipe }
            else null) ?: candidates.firstOrNull { (_, catalog) ->
            val candidate = catalog?.plan(plan.voiceIds)
            candidate != null && candidate.liveRecipes == plan.liveRecipes && candidate.liveRate == plan.liveRate
        } ?: return null
        val ids = plan.voiceIds.distinct()
        var effective = current.narrationControlsByProfile["${profile.first}/${ids.first()}"] ?: return null
        for (i in 1 until ids.size) {
            val next = current.narrationControlsByProfile["${profile.first}/${ids[i]}"] ?: return null
            effective = effective.intersect(next) ?: return null
        }
        return effective
    }

    fun hasPreparedBlockNarrationConflict(expected: Endpoint?): Boolean =
        expected != null && narrationControlWasRequested(expected) && emotionFor(expected)?.paragraphPacing == false

    fun narrationControlWasRequested(expected: Endpoint): Boolean =
        isAllowed(expected) && requestedNarrationControl(expected) != null

    fun requestedNarrationControl(expected: Endpoint): ReaderNarrationControl? {
        if (!isAllowed(expected)) return null
        return ReaderNarrationControl.decode(prefs.getString("narration_controls_remote_approved", null))
    }

    fun narrationControlFor(expected: Endpoint): ReaderNarrationControl? {
        val requested = requestedNarrationControl(expected) ?: return null
        val available = availableNarrationControlsFor(expected) ?: return null
        if (available.recipe != requested.recipe || !available.supports(requested)) return null
        return requested
    }

    fun needsNarrationControlsChoice(expected: Endpoint?): Boolean =
        expected != null && narrationControlWasRequested(expected) && narrationControlFor(expected) == null

    fun narrationControlMatches(expected: Endpoint, selected: ReaderNarrationControl?): Boolean =
        narrationControlWasRequested(expected) == (selected != null) && narrationControlFor(expected) == selected

    fun setNarrationControl(expected: Endpoint, control: ReaderNarrationControl?): Boolean {
        if (!isAllowed(expected)) return false
        val active = control?.takeIf { it.isActive }
        if (active != null) {
            val available = availableNarrationControlsFor(expected) ?: return false
            if (available.recipe != active.recipe || !available.supports(active)) return false
        }
        prefs.edit().putString("narration_controls_remote_approved", active?.encode()).apply()
        return true
    }

    private fun collectLiveNarrationControls(capabilities: ReaderCapabilities): Map<String, ReaderNarrationControlsCapability> =
        buildMap {
            for ((profile, catalog) in listOf(
                "adaptive" to capabilities.adaptive,
                "mixed" to capabilities.mixedVoices,
                "adaptive-flash" to capabilities.adaptiveFlashSr,
                "mixed-flash" to capabilities.mixedFlashVoices,
            )) {
                for ((id, voice) in catalog?.live.orEmpty()) {
                    voice.narrationControls?.let { put("$profile/$id", it) }
                }
            }
        }

    private fun encodeNarrationControlsMap(map: Map<String, ReaderNarrationControlsCapability>): String? {
        if (map.isEmpty()) return null
        return map.entries.sortedBy { it.key }.joinToString("\n") { (id, cap) ->
            "$id\t${cap.encode()}"
        }
    }

    private fun decodeNarrationControlsMap(raw: String?): Map<String, ReaderNarrationControlsCapability> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, ReaderNarrationControlsCapability>()
        for (line in raw.lineSequence()) {
            val idx = line.indexOf('\t')
            if (idx <= 0) continue
            val id = line.substring(0, idx)
            val cap = ReaderNarrationControlsCapability.decode(line.substring(idx + 1)) ?: continue
            out[id] = cap
        }
        return out
    }

    fun liveTransportPolicy(): LiveTransportPolicy {
        val raw = prefs.getString("live_transport_policy", null)
        val (policy, migrated) = LiveTransportPolicy.fromPersisted(raw)
        if (migrated) {
            prefs.edit().putString("live_transport_policy", policy.name).apply()
        }
        return policy
    }

    fun rawLiveTransportPolicy(): String? = prefs.getString("live_transport_policy", null)

    fun setLiveTransportPolicy(policy: LiveTransportPolicy) {
        prefs.edit().putString("live_transport_policy", policy.name).apply()
    }

    fun remove() = synchronized(prefs) {
        // Keep advancing across removal so re-adding even the identical configuration cannot
        // authorize a WAV chosen under the deleted configuration.
        prefs.edit().clear().putLong(CONFIG_EPOCH, Math.incrementExact(prefs.getLong(CONFIG_EPOCH, 0L))).apply()
    }

    fun removeExpected(expected: Endpoint): Boolean = synchronized(prefs) {
        if (!sameEndpoint(configured(), expected)) return@synchronized false
        remove()
        true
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

private fun ReaderEmotionProfile.approvalIdentity(): String = buildString {
    append(recipe)
    if (version == 2 || offlineVoices != voices || adaptiveOfflineVoices != voices) {
        append("\tv").append(version)
        for ((voice, voiceRecipe) in voices.toSortedMap()) {
            append('\t').append(voice)
                .append('\t').append(voiceRecipe)
                .append('\t').append(offlineVoices[voice].orEmpty())
                .append('\t').append(adaptiveOfflineVoices[voice].orEmpty())
        }
    } else {
        for ((voice, voiceRecipe) in voices.toSortedMap()) append('\t').append(voice).append('\t').append(voiceRecipe)
    }
}

private fun decodeEmotionProfile(value: String?): ReaderEmotionProfile? = runCatching {
    val fields = requireNotNull(value).split('\t')
    if (fields.size >= 2 && fields[1] == "v2") {
        val rest = fields.drop(2)
        require(rest.size in 4..32 && rest.size % 4 == 0)
        val entries = rest.chunked(4)
        val voices = linkedMapOf<String, String>()
        val offline = linkedMapOf<String, String>()
        val adaptiveOffline = linkedMapOf<String, String>()
        for ((voice, live, off, adaptOff) in entries) {
            voices[voice] = live
            offline[voice] = off
            adaptiveOffline[voice] = adaptOff
        }
        require(voices.size == entries.size)
        ReaderEmotionProfile(fields.first(), voices, version = 2, offlineVoices = offline, adaptiveOfflineVoices = adaptiveOffline)
    } else {
        require(fields.size in 1..17 && fields.size % 2 == 1)
        val entries = fields.drop(1).chunked(2)
        val voices = entries.associate { it[0] to it[1] }
        require(voices.size == entries.size)
        ReaderEmotionProfile(fields.first(), voices)
    }
}.getOrNull()
