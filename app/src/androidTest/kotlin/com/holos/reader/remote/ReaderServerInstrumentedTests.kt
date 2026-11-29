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
            check(settings.needsExplicitSingleVoice(first, true))
            check(settings.chooseSingleVoice(first))
            check(!settings.needsExplicitSingleVoice(first, true))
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
