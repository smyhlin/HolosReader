package com.holos.reader.opds

import com.holos.reader.remote.ReaderAdaptivePlan
import com.holos.reader.remote.ReaderApiException
import com.holos.reader.remote.ReaderApiProblem
import com.holos.reader.remote.ReaderRequestCancellation
import com.holos.reader.remote.readPreparedEmotionPcmStream
import com.holos.reader.tts.CustomVoiceLoader
import com.holos.reader.ui.formatPrivateVoiceEnrollmentError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Wave2OpdsVoiceRegressionTest {

    // --- R815: OPDS 2 JSON acquisition link size -> epubLength ---

    @Test
    fun r815_opdsJsonPreservesSelectedLinkSizeAndRejectsInvalidSizes() {
        val base = URI("https://books.example/feed")
        val jsonA = """
            {
              "metadata": {"title": "Catalog"},
              "publications": [{
                "metadata": {"title": "River", "identifier": "urn:example:river", "modified": "2026-12-19T09:00:00Z"},
                "links": [
                  {"rel": "http://opds-spec.org/acquisition", "href": "/other.epub", "type": "application/epub+zip", "size": 999999},
                  {"rel": "http://opds-spec.org/acquisition/open-access", "href": "/river.epub", "type": "application/epub+zip", "size": 100000}
                ]
              }]
            }
        """.trimIndent()
        val jsonB = jsonA.replace("100000", "200000")

        val entryA = OpdsCatalog.feed(ByteArrayInputStream(jsonA.toByteArray()), base).entries.single()
        val entryB = OpdsCatalog.feed(ByteArrayInputStream(jsonB.toByteArray()), base).entries.single()
        assertEquals(100_000L, entryA.epubLength)
        assertEquals(200_000L, entryB.epubLength)
        assertNotEquals(
            computeOpdsAcquisitionKey(base.toString(), "", entryA),
            computeOpdsAcquisitionKey(base.toString(), "", entryB),
        )

        // Invalid sizes (negative, fractional, zero, overflow) leave epubLength null without rejecting feed
        for (bad in listOf("-10", "0", "12.5", "99999999999999999999999999")) {
            val badJson = """
                {
                  "metadata": {"title": "Catalog"},
                  "publications": [{
                    "metadata": {"title": "River"},
                    "links": [{"rel": "http://opds-spec.org/acquisition", "href": "/river.epub", "type": "application/epub+zip", "size": $bad}]
                  }]
                }
            """.trimIndent()
            val entry = OpdsCatalog.feed(ByteArrayInputStream(badJson.toByteArray()), base).entries.single()
            assertNull("Bad size $bad should produce null epubLength", entry.epubLength)
        }
    }

    // --- R816: OPDS series filter matches displayed "Volume 2" / "Том 2" / "2" ---

    @Test
    fun r816_seriesViewFilterFindsDisplayedLocalizedVolumeLabelsAndPositions() {
        val base = URI("https://books.example/feed")
        val json = """
            {
              "metadata": {"title": "Catalog"},
              "publications": [
                {"metadata": {"title": "Zulu", "belongsTo": {"series": {"name": "Tide Cycle", "position": 1}}},
                 "links": [{"rel": "http://opds-spec.org/acquisition", "href": "/z.epub", "type": "application/epub+zip"}]},
                {"metadata": {"title": "Alpha", "belongsTo": {"series": {"name": "Tide Cycle", "position": 2}}},
                 "links": [{"rel": "http://opds-spec.org/acquisition", "href": "/a.epub", "type": "application/epub+zip"}]},
                {"metadata": {"title": "Interlude", "belongsTo": {"series": {"name": "Tide Cycle", "position": 3.5}}},
                 "links": [{"rel": "http://opds-spec.org/acquisition", "href": "/i.epub", "type": "application/epub+zip"}]}
              ]
            }
        """.trimIndent()
        val feed = OpdsCatalog.feed(ByteArrayInputStream(json.toByteArray()), base)

        assertEquals(listOf("Alpha"), filterOpdsFeedPage(feed, "Volume 2", isSeriesView = true).entries.map { it.title })
        assertEquals(listOf("Alpha"), filterOpdsFeedPage(feed, "Том 2", isSeriesView = true).entries.map { it.title })
        assertEquals(listOf("Interlude"), filterOpdsFeedPage(feed, "3.5", isSeriesView = true).entries.map { it.title })
        assertEquals(listOf("Alpha"), filterOpdsFeedPage(feed, "Alpha", isSeriesView = true).entries.map { it.title })
        assertEquals(3, filterOpdsFeedPage(feed, "", isSeriesView = true).entries.size)
    }

    // --- R822: Reject oversized .pt voice storage (512 float32 / 256 float64) ---

    private fun buildPtZip(floatCount: Int, doubles: Boolean = false): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("archive/byteorder"))
            zos.write("little".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("archive/version"))
            zos.write("3\n".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("archive/data/0"))
            val buf = ByteBuffer.allocate(floatCount * if (doubles) 8 else 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 1..floatCount) {
                if (doubles) buf.putDouble(i.toDouble()) else buf.putFloat(i.toFloat())
            }
            zos.write(buf.array())
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    @Test
    fun r822_ptVoiceLoaderAcceptsExact256Float32AndRejectsUndersizedOrOversized() {
        val ok = CustomVoiceLoader.parseVoiceBytes(buildPtZip(256), "voice.pt")
        assertEquals(256, ok.size)
        assertEquals(1f, ok[0], 0.0001f)
        assertEquals(256f, ok[255], 0.0001f)

        for ((label, bytes) in listOf(
            "255 float32" to buildPtZip(255),
            "512 float32" to buildPtZip(512),
            "256 float64" to buildPtZip(256, doubles = true),
        )) {
            try {
                CustomVoiceLoader.parseVoiceBytes(bytes, "voice.pt")
                fail("Expected $label .pt storage to be rejected")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("1024"))
            }
        }
    }

    // --- R823: Distinct 409 error messaging for private_voice_limit vs voice_enrollment_conflict ---

    @Test
    fun r823_privateVoice409DistinguishesQuotaFromConflictInEnAndUk() {
        val quotaErr = ReaderApiException(ReaderApiProblem.SERVER, 409, errorCode = "private_voice_limit")
        val conflictErr = ReaderApiException(ReaderApiProblem.SERVER, 409, errorCode = "voice_enrollment_conflict")
        val unknownErr = ReaderApiException(ReaderApiProblem.SERVER, 409, errorCode = null)

        val quotaEn = formatPrivateVoiceEnrollmentError(quotaErr, null, isUkrainian = false)
        val quotaUk = formatPrivateVoiceEnrollmentError(quotaErr, null, isUkrainian = true)
        assertTrue(quotaEn.contains("quota", ignoreCase = true))
        assertFalse(quotaEn.contains("retry", ignoreCase = true))
        assertTrue(quotaUk.contains("Ліміт", ignoreCase = true))

        val conflictEn = formatPrivateVoiceEnrollmentError(conflictErr, null, isUkrainian = false)
        val conflictUk = formatPrivateVoiceEnrollmentError(conflictErr, null, isUkrainian = true)
        assertFalse("Key conflict must not tell user to delete a voice", conflictEn.contains("remove", ignoreCase = true))
        assertTrue(conflictEn.contains("key", ignoreCase = true))
        assertTrue(conflictUk.contains("ключ", ignoreCase = true))

        val neutralEn = formatPrivateVoiceEnrollmentError(unknownErr, null, isUkrainian = false)
        assertTrue(neutralEn.contains("conflict", ignoreCase = true))
    }

    // --- R846: Live playback consent ignores aggregate offlineRecipe-only refresh ---

    @Test
    fun r846_adaptivePlanMatchesLivePlaybackSelectionAcrossOfflineCatalogRefresh() {
        val planBefore = ReaderAdaptivePlan(
            voiceIds = listOf("voice_a", "voice_b", "voice_a"),
            liveRecipes = listOf("live_a", "live_b", "live_a"),
            offlineRecipes = listOf("off_a", "off_b", "off_a"),
            offlineRecipe = "catalog_hash_v1",
            liveRate = 24000,
            offlineRate = 24000,
        )
        val planAfterUnusedPresetCAdded = planBefore.copy(offlineRecipe = "catalog_hash_v2")
        assertTrue(planBefore.matchesLivePlaybackSelection(planAfterUnusedPresetCAdded))

        val planLiveRecipeChanged = planBefore.copy(liveRecipes = listOf("live_a_v2", "live_b", "live_a_v2"))
        assertFalse(planBefore.matchesLivePlaybackSelection(planLiveRecipeChanged))

        val planVoiceChanged = planBefore.copy(voiceIds = listOf("voice_c", "voice_b", "voice_c"))
        assertFalse(planBefore.matchesLivePlaybackSelection(planVoiceChanged))

        val planLiveRateChanged = planBefore.copy(liveRate = 48000)
        assertFalse(planBefore.matchesLivePlaybackSelection(planLiveRateChanged))
    }

    // --- R849: F16 emotion PCM stream excludes local queue pause time from 5-min budget ---

    @Test
    fun r849_emotionPcmStreamSurvives301SecondLocalQueuePauseWithoutIncompatibleError() {
        val numBuffers = 58
        val chunkSize = 8192
        val payload = ByteArray(numBuffers * chunkSize) { (it and 0x7F).toByte() }
        var fakeNanos = 0L
        var callbacks = 0
        var receivedBytes = 0

        val total = readPreparedEmotionPcmStream(
            input = ByteArrayInputStream(payload),
            length = null,
            cap = 24 * 1024 * 1024,
            cancel = ReaderRequestCancellation(),
            mayContinue = { true },
            onPcm = { chunk ->
                callbacks++
                receivedBytes += chunk.size
                // Simulate a 301-second user pause while local playback queue is full on buffer 57
                if (callbacks == 57) {
                    fakeNanos += 301L * 1_000_000_000L
                }
            },
            nanoClock = {
                fakeNanos += 1_000_000L // 1 ms per active read
                fakeNanos
            },
        )
        assertEquals(numBuffers, callbacks)
        assertEquals(payload.size, total)
        assertEquals(payload.size, receivedBytes)
    }

    // --- R864: Prefer exact uk-UA metadata match over English in OPDS 2 ---

    @Test
    fun r864_opdsJsonPrefersExactLocaleTagUkUaOverEnglish() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("uk-UA"))
            val base = URI("https://catalog.example/books")
            for (tag in listOf("uk-UA", "uk-ua", "uk")) {
                val json = """
                    {
                      "metadata": {"title": "Test"},
                      "links": [{"rel":"self","type":"application/opds+json","href":"https://catalog.example/books"}],
                      "publications": [{
                        "metadata": {
                          "title": {"$tag":"Місяць","en":"Moon"},
                          "author": {"name":{"$tag":"Петро","en":"Peter"}},
                          "identifier":"urn:example:book",
                          "language":"uk"
                        },
                        "links": [{"rel":"http://opds-spec.org/acquisition/open-access","type":"application/epub+zip","href":"https://catalog.example/1.epub"}]
                      }]
                    }
                """.trimIndent()
                val feed = OpdsCatalog.feed(ByteArrayInputStream(json.toByteArray()), base)
                val entry = feed.entries.single()
                assertEquals("Tag $tag title", "Місяць", entry.title)
                assertEquals("Tag $tag author", listOf("Петро"), entry.authors)
                assertEquals(1, filterOpdsFeedPage(feed, "Місяць").entries.size)
                assertEquals(1, filterOpdsFeedPage(feed, "Петро").entries.size)
            }

            // When both uk-UA and uk exist, prefer exact uk-UA
            val bothJson = """
                {
                  "metadata": {"title": "Test"},
                  "publications": [{
                    "metadata": {
                      "title": {"uk":"Загальний","uk-UA":"Точний","en":"English"},
                      "author": {"name":{"uk":"Автор","uk-UA":"Точний Автор","en":"Author"}}
                    },
                    "links": [{"rel":"http://opds-spec.org/acquisition/open-access","type":"application/epub+zip","href":"https://catalog.example/1.epub"}]
                  }]
                }
            """.trimIndent()
            val both = OpdsCatalog.feed(ByteArrayInputStream(bothJson.toByteArray()), base).entries.single()
            assertEquals("Точний", both.title)
            assertEquals(listOf("Точний Автор"), both.authors)
        } finally {
            Locale.setDefault(original)
        }
    }
}
