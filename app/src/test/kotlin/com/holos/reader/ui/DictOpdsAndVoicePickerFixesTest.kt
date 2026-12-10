package com.holos.reader.ui

import com.holos.reader.dictionary.DictionaryLookupRequest
import com.holos.reader.dictionary.DictionaryLookupStatus
import com.holos.reader.dictionary.HdictPack
import com.holos.reader.dictionary.LocalDictionaryEngine
import com.holos.reader.opds.OpdsHttpException
import com.holos.reader.remote.ReaderVoiceEnrollment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI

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

    // ── #458: Detect same-origin HTTP 410 stale edition on OPDS EPUB acquisition ──────────────

    @Test
    fun r458_identifiesSameOriginStaleEditionAcquisition410() {
        val origin = URI("https://books.example.org/opds")
        val exactStale = OpdsHttpException(
            410,
            responseUrl = URI("https://books.example.org/opds/dl/abc"),
            errorCode = "opds_edition_changed",
        )
        val generic410 = OpdsHttpException(410, responseUrl = URI("https://books.example.org/opds/dl/abc"))
        val nullUrl410 = OpdsHttpException(410, responseUrl = null, errorCode = "opds_edition_changed")
        val crossOrigin410 = OpdsHttpException(
            410,
            responseUrl = URI("https://other.example.org/opds/dl/abc"),
            errorCode = "opds_edition_changed",
        )
        val sameOrigin503 = OpdsHttpException(503, responseUrl = URI("https://books.example.org/opds/dl/abc"))

        assertTrue(isOpdsStaleEditionAcquisitionError(origin, exactStale))
        assertFalse(isOpdsStaleEditionAcquisitionError(origin, generic410))
        assertFalse(isOpdsStaleEditionAcquisitionError(origin, nullUrl410))
        assertFalse(isOpdsStaleEditionAcquisitionError(origin, crossOrigin410))
        assertFalse(isOpdsStaleEditionAcquisitionError(origin, sameOrigin503))
        assertFalse(isOpdsStaleEditionAcquisitionError(origin, IOException("timeout")))
        assertEquals(
            "opds_edition_changed",
            com.holos.reader.opds.extractOpdsErrorCode("""{"error":"opds_edition_changed","message":"stale"}"""),
        )
        assertNull(com.holos.reader.opds.extractOpdsErrorCode("<html>410 Gone</html>"))
    }

    // ── #454: Secret-free saved state for private voice WAV picker across recreation ─────────

    @Test
    fun r454_roundTripsPendingPrivateVoicePickerStateWithoutSecretsAndRejectsTokenChange() {
        val cap = ReaderVoiceEnrollment(
            maxBytes = 4 * 1024 * 1024,
            minSeconds = 5,
            maxSeconds = 30,
            minSampleRate = 16_000,
            maxSampleRate = 48_000,
        )
        val state = PendingPrivateVoicePickerState("https://reader.example.org", 7L, cap)
        val encoded = state.encode()
        assertEquals(state, PendingPrivateVoicePickerState.decode(encoded))
        assertTrue(state.matches("https://reader.example.org", 7L, cap))
        // Same origin, different account/token generation must be rejected!
        assertFalse(state.matches("https://reader.example.org", 8L, cap))
        // Different origin with same generation must be rejected!
        assertFalse(state.matches("https://other.example.org", 7L, cap))
        assertNull(PendingPrivateVoicePickerState.decode(null))
        assertNull(PendingPrivateVoicePickerState.decode(""))
        assertNull(PendingPrivateVoicePickerState.decode("https://reader.example.org\n7\ninvalid"))
    }
}
