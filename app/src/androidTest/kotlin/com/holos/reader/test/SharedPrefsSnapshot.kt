package com.holos.reader.test

import android.content.Context

/**
 * Captures and atomically restores a [android.content.SharedPreferences] file so instrumented
 * tests never leave collateral mutations on an owner's configured server endpoint or preferences.
 */
internal class SharedPrefsSnapshot private constructor(
    private val context: Context,
    private val prefsName: String,
    private val values: Map<String, Any?>,
) {
    fun restore() {
        val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        for ((key, value) in values) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
        editor.commit()
    }

    companion object {
        fun capture(context: Context, prefsName: String): SharedPrefsSnapshot {
            val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            return SharedPrefsSnapshot(context.applicationContext, prefsName, HashMap(prefs.all))
        }
    }
}
