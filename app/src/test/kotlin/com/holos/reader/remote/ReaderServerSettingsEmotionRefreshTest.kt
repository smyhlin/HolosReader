package com.holos.reader.remote

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderServerSettingsEmotionRefreshTest {
    @Test
    fun adaptiveRecipeRefreshPreservesUnchangedParagraphEmotionAndBlocksChangedEmotion() {
        val prefs = InMemorySharedPreferences()
        val settings = ReaderServerSettings(prefs)
        val origin = ReaderOrigin.parse("https://emotion-refresh.invalid")
        val endpoint = ReaderServerSettings.Endpoint(origin, "refresh-token")

        val narrator = ReaderVoice("narrator", "live-n", "cpu", 24_000, true)
        val alternate = ReaderVoice("alternate", "live-a1", "cpu", 24_000, true)
        val offline = ReaderOfflineVoice(narrator.copy(recipe = "offline-n"), 2, 260, 2 * 1024 * 1024, 256, 1024, 16)
        val catalogV1 = ReaderAdaptiveCatalog(
            mapOf("narrator" to narrator, "alternate" to alternate),
            mapOf("narrator" to offline.voice, "alternate" to alternate.copy(recipe = "offline-a1")),
            "agg-v1",
        )
        val paragraphEmotion = ReaderEmotionProfile(READER_PARAGRAPH_PACING_RECIPE, emptyMap())
        val capsV1 = ReaderCapabilities(2000, narrator, offline, catalogV1, emotion = paragraphEmotion)

        assertTrue(settings.saveTested(endpoint, capsV1, null))
        assertTrue(settings.enableNarration(endpoint))
        val rolesV1 = settings.overview()!!.voiceCatalog!!.plan(listOf("narrator", "alternate", "alternate"))!!
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, rolesV1))
        assertTrue(settings.setEmotion(endpoint, paragraphEmotion))
        assertEquals(paragraphEmotion, settings.emotionFor(endpoint))

        // Server refreshes alternate voice recipe while keeping paragraph Emotion unchanged.
        val catalogV2 = ReaderAdaptiveCatalog(
            mapOf("narrator" to narrator, "alternate" to alternate.copy(recipe = "live-a2")),
            mapOf("narrator" to offline.voice, "alternate" to alternate.copy(recipe = "offline-a2")),
            "agg-v2",
        )
        val capsV2 = capsV1.copy(adaptive = catalogV2)
        assertTrue(settings.saveTested(endpoint, capsV2, endpoint))

        // Fail-closed before re-approval (stale plan dropped, emotion gated until re-approved).
        assertNull(settings.remoteVoicePlan(endpoint))
        assertTrue(settings.needsExplicitSingleVoice(endpoint))
        assertNull(settings.emotionFor(endpoint))
        assertTrue(settings.needsEmotionChoice(endpoint))

        // Candidate plan remains discoverable and approvable without disabling Emotion.
        val groups = settings.compatibleRoleGroups(endpoint)
        assertEquals(1, groups.size)
        assertEquals(setOf("narrator", "alternate"), groups.single().toSet())

        val rolesV2 = settings.overview()!!.voiceCatalog!!.plan(listOf("narrator", "alternate", "alternate"))!!
        assertTrue(settings.canChooseVoiceWithEmotion(endpoint, rolesV2))
        assertTrue(settings.chooseRemoteVoicePlan(endpoint, rolesV2))
        assertEquals(rolesV2, settings.remoteVoicePlan(endpoint))
        assertEquals(paragraphEmotion, settings.emotionFor(endpoint))
        assertFalse(settings.needsEmotionChoice(endpoint))

        // Negative control: if Emotion profile also changes, re-approval stays blocked.
        val changedEmotion = ReaderEmotionProfile("changed-emotion-v2", mapOf("narrator" to "live-n"))
        assertTrue(settings.saveTested(endpoint, capsV2.copy(emotion = changedEmotion), endpoint))
        assertFalse(settings.canChooseVoiceWithEmotion(endpoint, rolesV2))
        assertTrue(settings.compatibleRoleGroups(endpoint).isEmpty())
        assertFalse(settings.chooseRemoteVoicePlan(endpoint, rolesV2))

        // Negative control: unapproved endpoint cannot pass emotion compatibility check.
        assertFalse(settings.canChooseVoiceWithEmotion(ReaderServerSettings.Endpoint(origin, "other-token"), rolesV2))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) { if (value == null) removals.add(key) else { removals.remove(key); updates[key] = value } } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { if (values == null) removals.add(key) else { removals.remove(key); updates[key] = LinkedHashSet(values) } } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removals.remove(key); updates[key] = value } }
            override fun remove(key: String?) = apply { if (key != null) { updates.remove(key); removals.add(key) } }
            override fun clear() = apply { clearAll = true; updates.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(updates)
            }
        }
    }
}
