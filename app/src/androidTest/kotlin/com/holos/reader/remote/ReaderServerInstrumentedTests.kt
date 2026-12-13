package com.holos.reader.remote

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object ReaderServerInstrumentedTests {
    fun emotionOptInIsExplicitAndScopedToVerifiedDryProfile(context: Context) {
        withIsolatedSettings(context) { open ->
            val settings = open()
            val origin = ReaderOrigin.parse("https://emotion-fixture.invalid")
            val endpoint = ReaderServerSettings.Endpoint(origin, "emotion-fixture-token")
            val profile = ReaderEmotionProfile.research
            val primary = ReaderVoice("holos-uk", profile.voices.getValue("holos-uk"), "ort-cpu", 24_000, true)
            val alternate = ReaderVoice("holos-uk-speaker43", profile.voices.getValue("holos-uk-speaker43"), "ort-cpu", 24_000, true)
            val dryVoices = listOf(primary, alternate).associateBy(ReaderVoice::voice)
            val flash = ReaderFlashSrProfile(primary.voice, "flash-live", "flash-save")
            val caps = ReaderCapabilities(2000, primary,
                ReaderOfflineVoice(primary, 2, 260, 2 * 1024 * 1024, 256, 1024, 16),
                ReaderAdaptiveCatalog(dryVoices, dryVoices, "dry-aggregate"), flashSr = flash, emotion = profile)

            settings.save(endpoint)
            check(settings.enableNarration(endpoint) && !settings.setEmotion(endpoint, profile))
            check(settings.saveTested(endpoint, caps, endpoint))
            check(open().availableEmotionFor(endpoint)?.matches(profile) == true)
            check(!open().emotionWasRequested(endpoint) && open().emotionFor(endpoint) == null) { "Verified is not enabled" }

            check(settings.setFlashSr(endpoint, flash))
            check(!settings.setEmotion(endpoint, profile) && settings.availableEmotionFor(endpoint) == null)
            check(settings.setFlashSr(endpoint, null) && settings.setEmotion(endpoint, profile))
            check(open().emotionWasRequested(endpoint) && open().emotionFor(endpoint)?.matches(profile) == true)
            val contextual = ReaderContextualStressProfile(CONTEXTUAL_STRESS_FP32_PROFILE, "a".repeat(64))
            check(settings.saveTested(endpoint, caps.copy(contextualStress = contextual), endpoint))
            check(open().contextualStressFor(endpoint) == null)
            check(settings.setContextualStress(endpoint, contextual))
            check(open().emotionFor(endpoint) == profile && open().contextualStressFor(endpoint) == contextual)
            check(settings.saveTested(endpoint, caps, endpoint))
            check(open().needsContextualStressChoice(endpoint) && open().emotionFor(endpoint) == profile)
            check(settings.setContextualStress(endpoint, null))
            settings.markEmotionChanged(endpoint, profile)
            check(open().needsEmotionChoice(endpoint) && open().emotionWasRequested(endpoint))
            check(settings.saveTested(endpoint, caps, endpoint) && open().emotionFor(endpoint) == profile)
            check(!settings.setFlashSr(endpoint, flash) && settings.availableFlashSrFor(endpoint) == null)

            val roles = checkNotNull(settings.overview()?.voiceCatalog?.plan(listOf(primary.voice, alternate.voice, alternate.voice)))
            check(settings.chooseRemoteVoicePlan(endpoint, roles) && open().emotionFor(endpoint)?.matches(profile) == true)
            val stale = ReaderEmotionProfile("changed-emotion-recipe", profile.voices)
            check(settings.saveTested(endpoint, caps.copy(emotion = stale), endpoint))
            check(open().needsEmotionChoice(endpoint) && open().emotionFor(endpoint) == null)
            check(!settings.setEmotion(endpoint, profile)) { "Stale disclosure must not approve another profile" }
            check(settings.saveTested(endpoint, caps.copy(emotion = null), endpoint))
            check(open().emotionWasRequested(endpoint) && open().emotionFor(endpoint) == null)
            check(settings.saveTested(endpoint, caps, endpoint) && open().emotionFor(endpoint)?.matches(profile) == true)
            check(settings.setEmotion(endpoint, null))
            check(settings.saveTested(endpoint, caps, endpoint) && open().emotionFor(endpoint) == null)
            check(settings.setEmotion(endpoint, profile))

            val changedToken = ReaderServerSettings.Endpoint(origin, "emotion-fixture-new-token")
            check(settings.saveTested(changedToken, caps, endpoint))
            check(!settings.setEmotion(endpoint, profile) && settings.forNarration() == null)
            check(settings.enableNarration(changedToken) && !settings.emotionWasRequested(changedToken))
            check(settings.setEmotion(changedToken, profile))
            settings.disableNarration()
            check(settings.enableNarration(changedToken) && !settings.emotionWasRequested(changedToken))

            val publicWithoutBearer = ReaderServerSettings.Endpoint(origin, null)
            check(settings.saveTested(publicWithoutBearer, caps, changedToken))
            check(settings.enableNarration(publicWithoutBearer) && !settings.setEmotion(publicWithoutBearer, profile))
            val lan = ReaderServerSettings.Endpoint(ReaderOrigin.parsePrivateLanAddress("192.168.20.5:8080"),
                "emotion-fixture-lan-token", confirmedPlainLan = true)
            check(settings.saveTested(lan, caps, publicWithoutBearer))
            check(settings.enableNarration(lan) && !settings.setEmotion(lan, profile))
        }
    }

    fun verifiedVoiceChoicesPersistAndFailClosedWhenServerRecipesChange(context: Context) {
        withIsolatedSettings(context) { open ->
            val settings = open()
            val origin = ReaderOrigin.parse("https://voice-fixture.invalid")
            val endpoint = ReaderServerSettings.Endpoint(origin, "voice-fixture-token")
            val narrator = ReaderVoice("narrator", "live-n", "cpu", 24_000, true)
            val alternate = ReaderVoice("alternate", "live-a", "cpu", 24_000, true)
            val offline = ReaderOfflineVoice(narrator.copy(recipe = "offline-n"), 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
            val catalog = ReaderAdaptiveCatalog(
                listOf(narrator, alternate).associateBy(ReaderVoice::voice),
                listOf(offline.voice, alternate.copy(recipe = "offline-a")).associateBy(ReaderVoice::voice),
                "aggregate",
            )
            val caps = ReaderCapabilities(2000, narrator, offline, catalog)
            check(settings.saveTested(endpoint, caps, null) && settings.enableNarration(endpoint))
            val roles = checkNotNull(settings.overview()?.voiceCatalog?.plan(listOf("narrator", "alternate", "alternate")))
            check(settings.chooseRemoteVoicePlan(endpoint, roles))
            check(open().remoteVoicePlan(endpoint) == roles)
            check(!open().needsExplicitSingleVoice(endpoint))
            val fresh = catalog.copy(live = mapOf("narrator" to narrator, "alternate" to alternate.copy(recipe = "live-a2")))
            check(settings.saveTested(endpoint, caps.copy(adaptive = fresh), endpoint))
            check(settings.isAllowed(endpoint) && settings.adaptiveVoiceWasRequested(endpoint))
            check(settings.remoteVoicePlan(endpoint) == null && settings.needsExplicitSingleVoice(endpoint))
            check(!settings.chooseRemoteVoicePlan(endpoint, roles))
            val single = checkNotNull(settings.overview()?.voiceCatalog?.plan(List(3) { "alternate" }))
            check(settings.chooseRemoteVoicePlan(endpoint, single) && open().remoteVoicePlan(endpoint) == single)
            check(settings.saveTested(endpoint, caps.copy(adaptive = null), endpoint))
            check(settings.remoteVoicePlan(endpoint) == null && settings.needsExplicitSingleVoice(endpoint))

            val flash = ReaderFlashSrProfile("narrator", "flash-live", "flash-save")
            check(settings.chooseSingleVoice(endpoint))
            check(settings.saveTested(endpoint, caps.copy(flashSr = flash), endpoint))
            check(settings.setFlashSr(endpoint, flash) && open().flashSrFor(endpoint) == flash)
            check(!settings.chooseRemoteVoicePlan(endpoint, roles))
            check(settings.saveTested(endpoint, caps, endpoint))
            check(settings.needsFlashSrChoice(endpoint) && settings.flashSrFor(endpoint) == null)
            check(settings.setFlashSr(endpoint, null) && !settings.needsFlashSrChoice(endpoint))
            check(settings.chooseRemoteVoicePlan(endpoint, roles) && settings.remoteVoicePlan(endpoint) == roles)

            val wet = ReaderAdaptiveCatalog(
                catalog.live.mapValues { (_, voice) -> voice.copy(recipe = "flash-" + voice.recipe, sampleRate = 48000) },
                catalog.offline.mapValues { (_, voice) -> voice.copy(recipe = "flash-" + voice.recipe, sampleRate = 48000) },
                "flash-aggregate",
            )
            val withFlash = caps.copy(flashSr = flash, adaptiveFlashSr = wet)
            check(settings.saveTested(endpoint, withFlash, endpoint))
            val approved = checkNotNull(settings.availableFlashSrFor(endpoint))
            check(settings.setFlashSr(endpoint, approved))
            val refreshed = wet.copy(offlineRecipe = "flash-aggregate-refreshed")
            check(settings.saveTested(endpoint, withFlash.copy(adaptiveFlashSr = refreshed), endpoint))
            // R365/R552: aggregate-only offlineRecipe refresh preserves FlashSR approval when selected roles are unchanged
            check(!settings.needsFlashSrChoice(endpoint) && open().flashSrFor(endpoint)?.offlineRecipe == refreshed.offlineRecipe)
            check(settings.compatibleRoleGroups(endpoint).single().toSet() == setOf("narrator", "alternate"))
            check(!settings.chooseRemoteVoicePlan(ReaderServerSettings.Endpoint(origin, "another-token"), roles))
            check(settings.chooseRemoteVoicePlan(endpoint, roles))
            check(open().flashSrFor(endpoint)?.offlineRecipe == refreshed.offlineRecipe)

            // #142: Adaptive recipe refresh with unchanged paragraph Dynamic Emotions enabled
            val paragraphEmotion = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())
            val withEmotion = withFlash.copy(adaptiveFlashSr = refreshed, emotion = paragraphEmotion)
            check(settings.saveTested(endpoint, withEmotion, endpoint))
            check(settings.setEmotion(endpoint, paragraphEmotion))
            check(open().emotionFor(endpoint) == paragraphEmotion)
            val refreshedDry = catalog.copy(
                live = mapOf("narrator" to narrator, "alternate" to alternate.copy(recipe = "live-a3")),
                offline = mapOf("narrator" to offline.voice, "alternate" to alternate.copy(recipe = "offline-a3")),
            )
            val refreshedWet = ReaderAdaptiveCatalog(
                refreshedDry.live.mapValues { (_, voice) -> voice.copy(recipe = "flash-" + voice.recipe, sampleRate = 48000) },
                refreshedDry.offline.mapValues { (_, voice) -> voice.copy(recipe = "flash-" + voice.recipe, sampleRate = 48000) },
                "flash-aggregate-refreshed-2",
            )
            val refreshedWithEmotion = withEmotion.copy(adaptive = refreshedDry, adaptiveFlashSr = refreshedWet)
            check(settings.saveTested(endpoint, refreshedWithEmotion, endpoint))
            // Fail-closed before re-approval (no upload with stale plan)
            check(settings.remoteVoicePlan(endpoint) == null && settings.needsExplicitSingleVoice(endpoint))
            check(settings.emotionFor(endpoint) == null && settings.needsEmotionChoice(endpoint))
            // Candidate plan with unchanged paragraph Emotion remains selectable and re-approvable
            check(settings.compatibleRoleGroups(endpoint).single().toSet() == setOf("narrator", "alternate"))
            val updatedRoles = checkNotNull(settings.overview()?.voiceCatalog?.plan(listOf("narrator", "alternate", "alternate")))
            check(settings.chooseRemoteVoicePlan(endpoint, updatedRoles))
            check(open().remoteVoicePlan(endpoint) == updatedRoles)
            check(open().emotionFor(endpoint) == paragraphEmotion && !open().needsEmotionChoice(endpoint))
            check(open().flashSrFor(endpoint)?.offlineRecipe == refreshedWet.offlineRecipe)
            // Negative control: if Emotion profile also changed, re-approval stays blocked until Emotion is reconfirmed
            val changedEmotion = ReaderEmotionProfile("changed-emotion-v2", mapOf("narrator" to "live-n"))
            check(settings.saveTested(endpoint, refreshedWithEmotion.copy(emotion = changedEmotion), endpoint))
            check(settings.compatibleRoleGroups(endpoint).isEmpty())
            check(!settings.chooseRemoteVoicePlan(endpoint, updatedRoles))
        }
    }

    fun reopenedSettingsKeepOnlyTheTestedEndpointAndItsScopedToken(context: Context) {
        withIsolatedSettings(context) { openSettings ->
            val savedOrigin = ReaderOrigin.parse("https://fixture.test:9443")
            val savedEndpoint = ReaderServerSettings.Endpoint(savedOrigin, "fixture-token")
            val settings = openSettings()
            settings.save(savedEndpoint)
            check(settings.enableNarration(savedEndpoint))

            val reopened = openSettings()
            check(reopened.configured()?.origin?.address == "https://fixture.test:9443")
            check(reopened.isAllowed(savedEndpoint))
            val equivalentAddress = ReaderOrigin.parseUserAddress("FIXTURE.test:9443/")
            check(reopened.endpointForTest(equivalentAddress, null, false).token == "fixture-token")
            for (different in listOf("other.test:9443", "fixture.test", "192.0.2.12:9443")) {
                check(reopened.endpointForTest(ReaderOrigin.parseUserAddress(different), null, false).token == null)
            }

            val replacing = reopened.endpointForTest(equivalentAddress, "replacement-token", false)
            val removing = reopened.endpointForTest(equivalentAddress, null, true)
            check(replacing.token == "replacement-token" && removing.token == null)
            // Preparing an unsuccessful or canceled test cannot publish its candidate.
            check(openSettings().isAllowed(savedEndpoint))
            reopened.save(replacing)
            check(openSettings().configured()?.token == "replacement-token")
            check(openSettings().forNarration() == null)
            reopened.save(removing)
            check(openSettings().configured()?.origin?.address == savedOrigin.address)
            check(openSettings().configured()?.token == null)
            check(openSettings().forNarration() == null)
        }
    }

    fun narrationConsentIsBoundToTheSavedOriginAndToken(context: Context) {
        withIsolatedSettings(context) { openSettings ->
            val settings = openSettings()
            fun endpoint(address: String, token: String) = ReaderServerSettings.Endpoint(ReaderOrigin.parse(address), token)
            val first = endpoint("https://fixture.test", "first-test-token")
            val refreshed = endpoint("https://FIXTURE.test:443/", "first-test-token")
            val changedToken = endpoint("https://fixture.test", "second-test-token")
            val changedPort = endpoint("https://fixture.test:9443", "second-test-token")
            check(settings.forNarration() == null)
            settings.save(first)
            check(settings.forNarration() == null) { "Discovery must preserve the local default" }
            check(settings.enableNarration(first))
            check(!settings.needsExplicitSingleVoice(first))
            check(settings.chooseSingleVoice(first))
            check(!settings.needsExplicitSingleVoice(first))
            settings.save(refreshed)
            check(settings.forNarration()?.origin?.address == "https://fixture.test")
            check(settings.singleVoiceWasChosen(refreshed))
            settings.save(changedToken)
            check(settings.forNarration() == null)
            check(!settings.isAllowed(first))
            check(!settings.chooseSingleVoice(first))
            check(!settings.enableNarration(first)) { "An old dialog must not approve new credentials" }
            check(settings.enableNarration(changedToken))
            check(!settings.singleVoiceWasChosen(changedToken))
            settings.save(changedPort)
            check(settings.forNarration() == null)
            check(!settings.isAllowed(changedToken))
            check(!settings.enableNarration(changedToken)) { "An old dialog must not approve a different port" }
            check(settings.enableNarration(changedPort))
            settings.disableNarration()
            check(settings.forNarration() == null)
            check(settings.configured()?.origin?.address == "https://fixture.test:9443")
            settings.remove()
            check(settings.configured() == null)
        }
    }

    fun plaintextLanConsentDoesNotCarryAcrossOrigins(context: Context) {
        withIsolatedSettings(context) { openSettings ->
            val settings = openSettings()
            val https = ReaderOrigin.parseUserAddress("192.168.1.60:8443")
            val http = ReaderOrigin.parsePrivateLanAddress("192.168.1.60:8443")
            val httpsEndpoint = ReaderServerSettings.Endpoint(https, "https-fixture-token")
            settings.save(httpsEndpoint)
            check(settings.enableNarration(httpsEndpoint))
            check(runCatching { settings.endpointForTest(http, null, false) }.isFailure)
            check(runCatching { settings.save(ReaderServerSettings.Endpoint(http, "unapproved")) }.isFailure)
            check(settings.isAllowed(httpsEndpoint))
            val candidate = settings.endpointForTest(http, null, false, confirmedPlainLan = true)
            check(candidate.token == null)
            val confirmed = settings.endpointForTest(http, "lan-fixture-token", false, confirmedPlainLan = true)
            settings.save(confirmed)
            check(settings.forNarration() == null)
            check(!settings.isAllowed(httpsEndpoint))
            check(settings.enableNarration(confirmed))
            check(openSettings().forNarration()?.confirmedPlainLan == true)
            check(openSettings().endpointForTest(https, null, false).token == null)
            check(openSettings().endpointForTest(
                ReaderOrigin.parsePrivateLanAddress("192.168.1.60:8444"), null, false, confirmedPlainLan = true,
            ).token == null)
        }
    }

    fun discoversAndroidNsdAdvertisementWithoutConnecting(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val manager = checkNotNull(context.getSystemService(NsdManager::class.java))
        val ready = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val result = AtomicReference<List<ReaderLanCandidate>>()
        val registered = AtomicReference<NsdServiceInfo>()
        val name = "Holos fixture ${UUID.randomUUID().toString().take(8)}"
        val service = NsdServiceInfo().apply {
            serviceName = name
            serviceType = READER_DNS_SD_TYPE
            port = 38443
            setAttribute("scheme", "https")
            setAttribute("api", "1")
            setAttribute("host", "reader-fixture.invalid")
        }
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { registered.set(info); ready.countDown() }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { ready.countDown() }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        var discovery: ReaderLanDiscovery? = null
        try {
            manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, registration)
            check(ready.await(10, TimeUnit.SECONDS) && registered.get() != null) { "Android did not register fixture NSD service" }
            instrumentation.runOnMainSync {
                discovery = ReaderLanDiscovery(context) { browse ->
                    result.set(browse.candidates)
                    returned.countDown()
                }.also(ReaderLanDiscovery::start)
            }
            check(returned.await(15, TimeUnit.SECONDS)) { "Android fixture NSD discovery did not finish" }
            check(result.get()?.any {
                it.name == registered.get().serviceName && it.origin.address == "https://reader-fixture.invalid:38443"
            } == true) { "Android did not resolve the advertised service type, HTTPS identity, and port" }
        } finally {
            instrumentation.runOnMainSync { discovery?.cancel() }
            runCatching { manager.unregisterService(registration) }
        }
    }

    /** External manual lab gate: this process intentionally never registers its own service. */
    fun discoversExternalReaderAdvertisement(instrumentation: Instrumentation, expectedName: String, expectedOrigin: String) {
        val done = CountDownLatch(1)
        val result = AtomicReference<ReaderLanBrowseResult>()
        var discovery: ReaderLanDiscovery? = null
        try {
            instrumentation.runOnMainSync {
                discovery = ReaderLanDiscovery(instrumentation.targetContext) {
                    result.set(it)
                    done.countDown()
                }.also(ReaderLanDiscovery::start)
            }
            check(done.await(16, TimeUnit.SECONDS)) { "External DNS-SD browse exceeded its deadline" }
            val snapshot = checkNotNull(result.get())
            check(snapshot.candidates.any { it.name == expectedName && it.origin.address == expectedOrigin }) {
                "External DNS-SD advertiser was not resolved; state=${snapshot.emptyReason}, candidates=${snapshot.candidates.size}"
            }
        } finally {
            instrumentation.runOnMainSync { discovery?.cancel() }
        }
    }

    private fun withIsolatedSettings(context: Context, test: (() -> ReaderServerSettings) -> Unit) {
        val preferenceName = "reader-server-test-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(preferenceName, mode)
        }
        try {
            test { ReaderServerSettings(isolated) }
        } finally {
            context.deleteSharedPreferences(preferenceName)
        }
    }
}
