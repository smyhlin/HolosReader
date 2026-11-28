package com.holos.reader.remote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.UUID

object ReaderServerInstrumentedTests {
    fun narrationConsentIsBoundToTheSavedOriginAndToken(context: Context) {
        val preferenceName = "reader-server-test-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(preferenceName, mode)
        }
        val settings = ReaderServerSettings(isolated)
        fun endpoint(address: String, token: String) = ReaderServerSettings.Endpoint(ReaderOrigin.parse(address), token)
        val first = endpoint("https://fixture.test", "first-test-token")
        val refreshed = endpoint("https://FIXTURE.test:443/", "first-test-token")
        val changedToken = endpoint("https://fixture.test", "second-test-token")
        val changedPort = endpoint("https://fixture.test:9443", "second-test-token")
        try {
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
        } finally {
            settings.remove()
            context.deleteSharedPreferences(preferenceName)
        }
    }
}
