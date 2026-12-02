package com.holos.reader.tts

import android.content.SharedPreferences
import com.holos.reader.epub.PortableLibraryBackup
import com.holos.reader.ui.ReaderCustomPalettePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class ReaderPreferencesUpgradeTest {

    /**
     * Strict in-memory SharedPreferences matching Android SharedPreferencesImpl's
     * ClassCastException behavior on type mismatches.
     */
    private class StrictInMemoryPrefs(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>().apply { putAll(initial) }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

        override fun getString(key: String, defValue: String?): String? =
            (map[key] as String?) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as MutableSet<String>?) ?: defValues

        override fun getInt(key: String, defValue: Int): Int {
            val v = map[key] ?: return defValue
            return v as Int
        }

        override fun getLong(key: String, defValue: Long): Long {
            val v = map[key] ?: return defValue
            return v as Long
        }

        override fun getFloat(key: String, defValue: Float): Float {
            val v = map[key] ?: return defValue
            return v as Float
        }

        override fun getBoolean(key: String, defValue: Boolean): Boolean {
            val v = map[key] ?: return defValue
            return v as Boolean
        }

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private var clearAll = false
            private val updates = LinkedHashMap<String, Any?>()

            override fun putString(key: String, value: String?) = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { updates[key] = values }
            override fun putInt(key: String, value: Int) = apply { updates[key] = value }
            override fun putLong(key: String, value: Long) = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
            override fun remove(key: String) = apply { updates[key] = REMOVED }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in updates) {
                    if (v === REMOVED || v == null) map.remove(k) else map[k] = v
                }
            }
        }

        private companion object {
            val REMOVED = Any()
        }
    }

    @Test
    fun pre58565088WrongTypedFloatKeysReadRepairAndPreserveColorsAndBounds() {
        val backing = StrictInMemoryPrefs(
            mapOf(
                // Exact wrong-typed <float> values persisted by pre-58565088 backup restore
                "dialogue_bg_color" to 0xFF334455.toInt().toFloat(),
                "dialogue_text_color" to 0xFF112233.toInt().toFloat(),
                "reading_ruler_line_count" to 3.0f,
                "reading_ruler_color" to 0xFF228855.toInt().toFloat(),
                "reading_ruler_opacity_pct" to 35.0f,
                "reading_goal_daily_min" to 45.0f,
                "reading_goal_weekly_min" to 240.0f,
                // Also verify palette/background & float keys stored under wrong numeric types
                "reader_custom_bg_color" to 0xFFF4ECD8.toInt().toFloat(),
                "reader_custom_text_color" to 0xFF2B2118.toInt().toLong(),
                "reader_custom_accent_color" to "${0xFF9A3412.toInt()}",
                "reader_bg_dimming" to 120.0f, // out of bounds -> must clamp to 85
                "reading_ruler_position_fraction" to 1, // Int stored for Float key
            ),
        )
        val prefs = ReaderPreferences(backing)

        assertEquals(0xFF334455.toInt(), prefs.dialogueBackgroundColor)
        assertEquals(0xFF112233.toInt(), prefs.dialogueTextColor)
        assertEquals(3, prefs.readingRulerLineCount)
        assertEquals(0xFF228855.toInt(), prefs.readingRulerColor)
        assertEquals(35, prefs.readingRulerOpacityPct)
        assertEquals(45, prefs.dailyGoalMinutes)
        assertEquals(240, prefs.weeklyGoalMinutes)
        assertEquals(0xFFF4ECD8.toInt(), prefs.readerCustomBgColor)
        assertEquals(0xFF2B2118.toInt(), prefs.readerCustomTextColor)
        assertEquals(0xFF9A3412.toInt(), prefs.readerCustomAccentColor)
        assertEquals(ReaderCustomPalettePolicy.MAX_DIMMING_PERCENT, prefs.readerBackgroundDimming)
        assertEquals(1.0f, prefs.readingRulerPositionFraction, 0.0001f)

        // Underlying entries are now repaired to their exact expected XML types
        val repaired = backing.all
        assertTrue(repaired["dialogue_bg_color"] is Int)
        assertTrue(repaired["dialogue_text_color"] is Int)
        assertTrue(repaired["reading_ruler_line_count"] is Int)
        assertTrue(repaired["reading_ruler_color"] is Int)
        assertTrue(repaired["reading_ruler_opacity_pct"] is Int)
        assertTrue(repaired["reading_goal_daily_min"] is Int)
        assertTrue(repaired["reading_goal_weekly_min"] is Int)
        assertTrue(repaired["reader_custom_bg_color"] is Int)
        assertTrue(repaired["reader_custom_text_color"] is Int)
        assertTrue(repaired["reader_custom_accent_color"] is Int)
        assertTrue(repaired["reader_bg_dimming"] is Int)
        assertTrue(repaired["reading_ruler_position_fraction"] is Float)
        assertEquals(0, prefs.repairLegacyNumericPreferences(synchronous = true))
    }

    @Test
    fun corruptAndNonFiniteValuesFallBackToDefaultsAndClearBadEntries() {
        val backing = StrictInMemoryPrefs(
            mapOf(
                "reading_ruler_color" to Float.NaN,
                "reading_ruler_line_count" to "not-a-number",
                "reading_goal_daily_min" to Long.MAX_VALUE,
                "dialogue_bg_color" to true,
                "font_sp" to Float.POSITIVE_INFINITY,
                "reading_ruler_position_fraction" to "bad-float",
            ),
        )
        val prefs = ReaderPreferences(backing)

        assertEquals(0xFF4F8BFF.toInt(), prefs.readingRulerColor)
        assertEquals(1, prefs.readingRulerLineCount)
        assertEquals(0, prefs.dailyGoalMinutes)
        assertEquals(0, prefs.dialogueBackgroundColor)
        assertEquals(19f, prefs.fontSizeSp, 0.0001f)
        assertEquals(0.38f, prefs.readingRulerPositionFraction, 0.0001f)

        // Corrupt entries removed so subsequent reads hit clean defaults
        assertFalse(backing.contains("reading_ruler_color"))
        assertFalse(backing.contains("reading_ruler_line_count"))
        assertFalse(backing.contains("reading_goal_daily_min"))
        assertFalse(backing.contains("dialogue_bg_color"))
        assertFalse(backing.contains("font_sp"))
        assertFalse(backing.contains("reading_ruler_position_fraction"))
    }

    @Test
    fun missingKeysReturnDefaultsAndAlreadyCorrectValuesRemainUntouched() {
        val empty = StrictInMemoryPrefs()
        val emptyPrefs = ReaderPreferences(empty)

        assertEquals(ReaderTheme.DARK, emptyPrefs.theme)
        assertNull(emptyPrefs.readerThemeOverride)
        assertEquals(0xFF4F8BFF.toInt(), emptyPrefs.readingRulerColor)
        assertEquals(1, emptyPrefs.readingRulerLineCount)
        assertEquals(20, emptyPrefs.readingRulerOpacityPct)
        assertEquals(0.38f, emptyPrefs.readingRulerPositionFraction, 0.0001f)
        assertEquals(0, emptyPrefs.dialogueBackgroundColor)
        assertEquals(0, emptyPrefs.dialogueTextColor)
        assertEquals(0, emptyPrefs.dailyGoalMinutes)
        assertEquals(0, emptyPrefs.weeklyGoalMinutes)
        assertTrue(empty.all.isEmpty())

        val correct = StrictInMemoryPrefs(
            mapOf(
                "reading_ruler_color" to 0xFF228855.toInt(),
                "reading_ruler_line_count" to 4,
                "reading_ruler_opacity_pct" to 30,
                "reading_ruler_position_fraction" to 0.55f,
                "dialogue_bg_color" to 0xFF334455.toInt(),
                "dialogue_text_color" to 0xFF112233.toInt(),
                "reading_goal_daily_min" to 60,
                "reading_goal_weekly_min" to 300,
            ),
        )
        val correctPrefs = ReaderPreferences(correct)
        assertEquals(0, correctPrefs.repairLegacyNumericPreferences(synchronous = true))
        assertEquals(0xFF228855.toInt(), correctPrefs.readingRulerColor)
        assertEquals(4, correctPrefs.readingRulerLineCount)
        assertEquals(30, correctPrefs.readingRulerOpacityPct)
        assertEquals(0.55f, correctPrefs.readingRulerPositionFraction, 0.0001f)
    }

    @Test
    fun applySafePreferencesCoercesNumbersAndEnforcesDocumentedExclusions() {
        val backing = StrictInMemoryPrefs()
        val prefs = ReaderPreferences(backing)

        prefs.applySafePreferences(
            mapOf(
                "reading_ruler_color" to BigDecimal(0xFF228855.toInt()),
                "reading_ruler_line_count" to 3.0,
                "reading_ruler_opacity_pct" to 35.0,
                "reading_ruler_position_fraction" to 0.42,
                "dialogue_bg_color" to 0xFF334455.toInt().toDouble(),
                "dialogue_text_color" to 0xFF112233.toInt().toDouble(),
                "reading_goal_daily_min" to 45.0,
                "reading_goal_weekly_min" to 240.0,
                "font_sp" to 21,
                // Documented exclusions must never be persisted
                "bearer_token" to "secret-tok",
                "server_url" to "https://private.lan",
                "custom_voice_id" to "my-voice",
                "reader_bg_image_path" to "/data/local/bg.png",
            ),
            synchronous = true,
        )

        val stored = backing.all
        assertEquals(0xFF228855.toInt(), stored["reading_ruler_color"])
        assertEquals(3, stored["reading_ruler_line_count"])
        assertEquals(35, stored["reading_ruler_opacity_pct"])
        assertEquals(0.42f, stored["reading_ruler_position_fraction"])
        assertEquals(0xFF334455.toInt(), stored["dialogue_bg_color"])
        assertEquals(0xFF112233.toInt(), stored["dialogue_text_color"])
        assertEquals(45, stored["reading_goal_daily_min"])
        assertEquals(240, stored["reading_goal_weekly_min"])
        assertEquals(21.0f, stored["font_sp"])
        assertFalse(stored.containsKey("bearer_token"))
        assertFalse(stored.containsKey("server_url"))
        assertFalse(stored.containsKey("custom_voice_id"))
        assertFalse(stored.containsKey("reader_bg_image_path"))
        assertTrue(PortableLibraryBackup.DOCUMENTED_EXCLUSIONS.contains("server_credentials_and_tokens"))
    }

    @Test
    fun bulkRepairMigratesAllWrongTypedKeysIdempotently() {
        val backing = StrictInMemoryPrefs(
            mapOf(
                "reading_ruler_color" to 0xFF228855.toInt().toFloat(),
                "reading_goal_daily_min" to 30.0f,
                "font_sp" to 20,
                "line_spacing" to Float.NaN,
            ),
        )
        val prefs = ReaderPreferences(backing)
        assertEquals(4, prefs.repairLegacyNumericPreferences(synchronous = true))
        assertEquals(0, prefs.repairLegacyNumericPreferences(synchronous = true))
        assertEquals(0xFF228855.toInt(), backing.all["reading_ruler_color"])
        assertEquals(30, backing.all["reading_goal_daily_min"])
        assertEquals(20.0f, backing.all["font_sp"])
        assertFalse(backing.contains("line_spacing"))
    }
}
