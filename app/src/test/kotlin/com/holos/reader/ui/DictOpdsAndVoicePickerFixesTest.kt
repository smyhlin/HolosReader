package com.holos.reader.ui

import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.HdictPack
import com.holos.reader.dictionary.LocalDictionaryEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class DictOpdsAndVoicePickerFixesTest {

    // ── #464: Offline UK -> UK dictionary fallback when imported UK pack misses a word ───────

    @Test
    fun r464_fallsBackToBundledUkEnPackWhenImportedUkUkPackMissesWord() {
        val bundledUkEn = listOf(
            "# id: bundled-uk-en",
            "# name: Starter UK-EN",
            "# source_lang: uk",
            "# target_lang: en",
            "# version: 1.0",
            "# license: CC0",
            "книжка\tкни\u0301жка\tіменник\tЗшите видання.\tbook; small book\t",
        ).joinToString("\n")
        val importedUkUk = listOf(
            "# id: user-uk-uk",
            "# name: User UK-UK",
            "# source_lang: uk",
            "# target_lang: uk",
            "# version: 1.0",
            "# license: CC0",
            "ліс\tліс\tіменник\tВеликий простір, зарослий деревами.\t\t",
        ).joinToString("\n")

        val ukEnPack = HdictPack.parse(ByteArrayInputStream(bundledUkEn.toByteArray()), fallbackId = "bundled-uk-en")
        val ukUkPack = HdictPack.parse(ByteArrayInputStream(importedUkUk.toByteArray()), fallbackId = "user-uk-uk")
        val engine = LocalDictionaryEngine(listOf(ukUkPack, ukEnPack))

        // 1. Exact UK -> UK hit still comes from imported UK -> UK pack.
        val exactHit = engine.lookup(DictionaryLookupRequest("ліс", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, exactHit.status)
        assertEquals("user-uk-uk", exactHit.entries.single().packId)
        assertEquals("uk", exactHit.entries.single().targetLang)

        // 2. Miss in imported UK -> UK pack falls back to bundled UK -> EN pack, preserving targetLang="en".
        val fallbackHit = engine.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, fallbackHit.status)
        assertEquals("bundled-uk-en", fallbackHit.entries.single().packId)
        assertEquals("en", fallbackHit.entries.single().targetLang)
        assertEquals("book; small book", fallbackHit.entries.single().translation)

        // 3. Direct UK -> EN lookup remains unchanged.
        val directUkEn = engine.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "en"))
        assertEquals(DictionaryLookupStatus.FOUND, directUkEn.status)
        assertEquals("bundled-uk-en", directUkEn.entries.single().packId)
    }

    @Test
    fun r464_bundledOnlyFallbackAndUkUkPriorityWhenBothPacksMatch() {
        val bundledUkEn = listOf(
            "# id: bundled-uk-en",
            "# name: Starter UK-EN",
            "# source_lang: uk",
            "# target_lang: en",
            "# version: 1.0",
            "# license: CC0",
            "книжка\tкни\u0301жка\tіменник\tЗшите видання.\tbook\t",
            "ліс\tліс\tіменник\tДерева.\tforest\t",
        ).joinToString("\n")
        val importedUkUk = listOf(
            "# id: user-uk-uk",
            "# name: User UK-UK",
            "# source_lang: uk",
            "# target_lang: uk",
            "# version: 1.0",
            "# license: CC0",
            "ліс\tліс\tіменник\tВеликий простір, зарослий деревами.\t\t",
        ).joinToString("\n")

        val ukEnPack = HdictPack.parse(ByteArrayInputStream(bundledUkEn.toByteArray()), fallbackId = "bundled-uk-en")
        val ukUkPack = HdictPack.parse(ByteArrayInputStream(importedUkUk.toByteArray()), fallbackId = "user-uk-uk")

        // Bundled-only setup: UK -> UK falls back to bundled UK -> EN.
        val bundledOnly = LocalDictionaryEngine(listOf(ukEnPack))
        val bundledHit = bundledOnly.lookup(DictionaryLookupRequest("книжка", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, bundledHit.status)
        assertEquals("bundled-uk-en", bundledHit.entries.single().packId)
        assertEquals("en", bundledHit.entries.single().targetLang)

        // Both packs contain "ліс": exact UK -> UK pack must win over UK -> EN fallback.
        val both = LocalDictionaryEngine(listOf(ukEnPack, ukUkPack))
        val priorityHit = both.lookup(DictionaryLookupRequest("ліс", sourceLang = "uk", targetLang = "uk"))
        assertEquals(DictionaryLookupStatus.FOUND, priorityHit.status)
        assertEquals("user-uk-uk", priorityHit.entries.single().packId)
        assertEquals("uk", priorityHit.entries.single().targetLang)
    }
}
