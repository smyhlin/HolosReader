package com.holos.reader.remote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.UUID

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
            settings.save(refreshed)
            check(settings.forNarration()?.origin?.address == "https://fixture.test")
            settings.save(changedToken)
            check(settings.forNarration() == null)
            check(!settings.isAllowed(first))
            check(!settings.enableNarration(first)) { "An old dialog must not approve new credentials" }
            check(settings.enableNarration(changedToken))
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
