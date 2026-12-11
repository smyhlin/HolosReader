package com.holos.reader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for Reader font catalog, typeface resolver consistency, Ukrainian glyph samples,
 * bold synthesis without silent system fallback, and embedded EPUB font precedence (#174).
 */
class ReaderFontCatalogTest {

    private data class FakeTypeface(val id: String, val bold: Boolean = false)

    private fun resolveWith(
        packagedAssets: Set<String>,
        familyKey: String,
        bold: Boolean = false,
    ): FakeTypeface = ReaderFontCatalog.resolveFace(
        familyKey = familyKey,
        bold = bold,
        loadAsset = { path -> if (path in packagedAssets) FakeTypeface(path) else null },
        synthesizeBold = { regular -> regular.copy(bold = true) },
        platformFace = { family, isBold -> FakeTypeface("platform:${family.key}", isBold) },
    )

    @Test
    fun rendersEveryAvailableRowTitleAndSubtitleInItsOwnResolvedTypeface() {
        val packagedFiles = setOf("NotoSerif-Regular.ttf", "DejaVuSerif.ttf", "NotoSansMono-Regular.ttf")
        val packagedAssets = packagedFiles.map { "fonts/$it" }.toSet()

        val rows = ReaderFontCatalog.buildPickerRows(
            packagedFontFiles = packagedFiles,
            savedFontKey = "NOTO_SERIF",
            isEnglish = true,
            resolveTypeface = { key -> resolveWith(packagedAssets, key) },
        )

        assertEquals(listOf("NOTO_SERIF", "DEJAVU_SERIF", "NOTO_MONO", "SANS", "SERIF", "MONO"), rows.map { it.key })
        assertEquals(1, rows.count { it.checked })
        assertTrue(rows.first { it.key == "NOTO_SERIF" }.checked)

        // Both selected and unselected rows must render title & subtitle in their own resolved typeface.
        for (row in rows) {
            val expected = resolveWith(packagedAssets, row.key)
            assertEquals("titleTypeface mismatch for ${row.key}", expected, row.titleTypeface)
            assertEquals("subtitleTypeface mismatch for ${row.key}", expected, row.subtitleTypeface)
            assertTrue("Missing Ukrainian sample for ${row.key}", ReaderFontCatalog.UKRAINIAN_GLYPH_SAMPLE in row.subtitle)
            assertTrue("TalkBack title must be non-blank for ${row.key}", row.title.isNotBlank())
        }
        // Distinct families must resolve to distinct faces (no silent collapse to one typeface).
        assertEquals(rows.size, rows.map { it.titleTypeface }.toSet().size)
    }

    @Test
    fun hidesUnpackagedBundledFontsInsteadOfPresentingSilentSystemFallbacks() {
        val nonePackaged = ReaderFontCatalog.availableOptions(emptySet())
        assertEquals(listOf("SANS", "SERIF", "MONO"), nonePackaged.map { it.key })

        val partialPackaged = ReaderFontCatalog.availableOptions(setOf("Carlito-Regular.ttf"))
        assertEquals(listOf("CARLITO", "SANS", "SERIF", "MONO"), partialPackaged.map { it.key })
    }

    @Test
    fun platformKeysAlwaysResolveToPlatformFamiliesEvenWhenBundledAssetsExist() {
        val allBundledAssets = ReaderFontCatalog.BUNDLED_CANDIDATES
            .flatMap { listOfNotNull(it.regularAsset, it.boldAsset) }
            .toSet()

        assertEquals(FakeTypeface("platform:SANS", false), resolveWith(allBundledAssets, "SANS", bold = false))
        assertEquals(FakeTypeface("platform:SERIF", false), resolveWith(allBundledAssets, "SERIF", bold = false))
        assertEquals(FakeTypeface("platform:MONO", false), resolveWith(allBundledAssets, "MONO", bold = false))
        assertEquals(FakeTypeface("platform:SERIF", true), resolveWith(allBundledAssets, "SERIF", bold = true))

        // Bundled Noto Serif and System Serif must stay distinct in both resolution and cache key.
        assertNotEquals(resolveWith(allBundledAssets, "NOTO_SERIF"), resolveWith(allBundledAssets, "SERIF"))
        assertNotEquals(
            ReaderFontCatalog.cacheKey("NOTO_SERIF", false),
            ReaderFontCatalog.cacheKey("SERIF", false),
        )
    }

    @Test
    fun boldSynthesizesFromBundledRegularWhenBoldAssetIsAbsent() {
        val regularOnly = setOf("fonts/NotoSerif-Regular.ttf")

        val regular = resolveWith(regularOnly, "NOTO_SERIF", bold = false)
        val bold = resolveWith(regularOnly, "NOTO_SERIF", bold = true)

        assertEquals(FakeTypeface("fonts/NotoSerif-Regular.ttf", bold = false), regular)
        assertEquals(FakeTypeface("fonts/NotoSerif-Regular.ttf", bold = true), bold)
        assertFalse(bold.id.startsWith("platform:"))
    }

    @Test
    fun boldPrefersDedicatedBoldAssetWhenPresent() {
        val bothAssets = setOf("fonts/NotoSerif-Regular.ttf", "fonts/NotoSerif-Bold.ttf")

        val bold = resolveWith(bothAssets, "NOTO_SERIF", bold = true)
        assertEquals(FakeTypeface("fonts/NotoSerif-Bold.ttf", bold = false), bold)
    }

    @Test
    fun offlineSavedBundledKeyFallsBackToMatchingPlatformFamilyWhenAssetMissing() {
        val platformOnly = setOf("SANS", "SERIF", "MONO")
        assertEquals("SERIF", ReaderFontCatalog.effectiveFontKey("NOTO_SERIF", platformOnly))
        assertEquals("SERIF", ReaderFontCatalog.effectiveFontKey("DEJAVU_SERIF", platformOnly))
        assertEquals("MONO", ReaderFontCatalog.effectiveFontKey("NOTO_MONO", platformOnly))
        assertEquals("SANS", ReaderFontCatalog.effectiveFontKey("CARLITO", platformOnly))
        assertEquals(FakeTypeface("platform:SERIF", false), resolveWith(emptySet(), "NOTO_SERIF"))
        assertEquals(FakeTypeface("platform:MONO", true), resolveWith(emptySet(), "NOTO_MONO", bold = true))
    }

    @Test
    fun preservesEmbeddedEpubFontPrecedenceWhenOverrideDisabled() {
        val embeddedBookFace = FakeTypeface("epub:BookEmbedded.ttf")
        val preferredFace = FakeTypeface("platform:MONO")

        val withBookPrecedence = ReaderFontCatalog.resolveEffectiveFace(
            overrideBookFont = false,
            bookFace = embeddedBookFace,
            resolvePreferred = { preferredFace },
        )
        assertSame(embeddedBookFace, withBookPrecedence)

        val withOverride = ReaderFontCatalog.resolveEffectiveFace(
            overrideBookFont = true,
            bookFace = embeddedBookFace,
            resolvePreferred = { preferredFace },
        )
        assertSame(preferredFace, withOverride)

        val withoutEmbedded = ReaderFontCatalog.resolveEffectiveFace(
            overrideBookFont = false,
            bookFace = null,
            resolvePreferred = { preferredFace },
        )
        assertSame(preferredFace, withoutEmbedded)
    }

    @Test
    fun sharedUkrainianGlyphSampleAppearsInPickerAndPreviewInBothLocales() {
        val glyphs = ReaderFontCatalog.UKRAINIAN_GLYPH_SAMPLE
        assertEquals("Ґґ Єє Іі Її", glyphs)
        assertTrue(glyphs in ReaderFontCatalog.pickerSample(isEnglish = false))
        assertTrue(glyphs in ReaderFontCatalog.pickerSample(isEnglish = true))
        assertTrue(glyphs in ReaderFontCatalog.previewSample(isEnglish = false))
        assertTrue(glyphs in ReaderFontCatalog.previewSample(isEnglish = true))
    }

    @Test
    fun bundledFontAssetsExistAndExposeExpectedCatalogEntries() {
        val fontsDir = java.io.File("src/main/assets/fonts").takeIf { it.isDirectory }
            ?: java.io.File("app/src/main/assets/fonts")
        assertTrue("Expected bundled fonts directory at ${fontsDir.path}", fontsDir.isDirectory)
        val packaged = fontsDir.list()?.toSet().orEmpty()
        assertTrue("OpenSans-Regular.ttf" in packaged)
        assertTrue("OpenSans-Bold.ttf" in packaged)
        assertTrue("LiberationSerif-Regular.ttf" in packaged)
        assertTrue("LiberationSerif-Bold.ttf" in packaged)
        assertTrue("DejaVuSerif.ttf" in packaged)
        assertTrue("DejaVuSerif-Bold.ttf" in packaged)

        val keys = ReaderFontCatalog.availableOptions(packaged).map { it.key }
        assertTrue("DEJAVU_SERIF" in keys)
        assertTrue("LIBERATION_SERIF" in keys)
        assertTrue("OPEN_SANS" in keys)
        assertTrue(keys.indexOf("OPEN_SANS") < keys.indexOf("SANS"))
    }

    @Test
    fun bundledFontLicenseNoticesExistInRootLicensesDirectory() {
        val licensesDir = java.io.File("../licenses").takeIf { it.isDirectory }
            ?: java.io.File("licenses")
        assertTrue("Expected root licenses directory at ${licensesDir.path}", licensesDir.isDirectory)
        val expected = mapOf(
            "open-sans-OFL.txt" to "SIL OPEN FONT LICENSE",
            "liberation-serif-OFL.txt" to "SIL OPEN FONT LICENSE",
            "dejavu-fonts-LICENSE.txt" to "Bitstream Vera Fonts Copyright",
        )
        for ((name, marker) in expected) {
            val file = java.io.File(licensesDir, name)
            assertTrue("Missing license file $name", file.isFile && file.length() > 100L)
            assertTrue("Unexpected content in $name", file.readText().contains(marker))
        }
    }
}
