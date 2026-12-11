package com.holos.reader.ui

/**
 * Pure font catalog & typeface resolution policy shared between the Reader font picker,
 * live preview, and Reader text renderer (#174).
 */
internal object ReaderFontCatalog {

    const val UKRAINIAN_GLYPH_SAMPLE = "Ґґ Єє Іі Її"

    enum class PlatformFamily(val key: String) {
        SANS("SANS"),
        SERIF("SERIF"),
        MONO("MONO"),
    }

    data class FontOption(
        val key: String,
        val labelUk: String,
        val labelEn: String,
        val regularAsset: String?,
        val boldAsset: String?,
        val platformFallback: PlatformFamily,
    ) {
        val isBundled: Boolean get() = regularAsset != null
        val regularFileName: String? get() = regularAsset?.removePrefix("fonts/")
        fun label(isEnglish: Boolean): String = if (isEnglish) labelEn else labelUk
    }

    data class FontPickerRow<T>(
        val key: String,
        val title: String,
        val subtitle: String,
        val checked: Boolean,
        val titleTypeface: T,
        val subtitleTypeface: T,
    )

    val BUNDLED_CANDIDATES: List<FontOption> = listOf(
        FontOption(
            key = "NOTO_SERIF",
            labelUk = "Noto Serif (книжковий)",
            labelEn = "Noto Serif (Book)",
            regularAsset = "fonts/NotoSerif-Regular.ttf",
            boldAsset = "fonts/NotoSerif-Bold.ttf",
            platformFallback = PlatformFamily.SERIF,
        ),
        FontOption(
            key = "NOTO_SERIF_DISPLAY",
            labelUk = "Noto Serif Display (літературний)",
            labelEn = "Noto Serif Display (Editorial)",
            regularAsset = "fonts/NotoSerifDisplay-Regular.ttf",
            boldAsset = "fonts/NotoSerifDisplay-Bold.ttf",
            platformFallback = PlatformFamily.SERIF,
        ),
        FontOption(
            key = "DEJAVU_SERIF",
            labelUk = "DejaVu Serif (e-ink стиль)",
            labelEn = "DejaVu Serif (E-Ink)",
            regularAsset = "fonts/DejaVuSerif.ttf",
            boldAsset = "fonts/DejaVuSerif-Bold.ttf",
            platformFallback = PlatformFamily.SERIF,
        ),
        FontOption(
            key = "LIBERATION_SERIF",
            labelUk = "Liberation Serif (друкована книга)",
            labelEn = "Liberation Serif (Classic Print)",
            regularAsset = "fonts/LiberationSerif-Regular.ttf",
            boldAsset = "fonts/LiberationSerif-Bold.ttf",
            platformFallback = PlatformFamily.SERIF,
        ),
        FontOption(
            key = "OPEN_SANS",
            labelUk = "Open Sans (читабельний без засічок)",
            labelEn = "Open Sans (Clean Sans)",
            regularAsset = "fonts/OpenSans-Regular.ttf",
            boldAsset = "fonts/OpenSans-Bold.ttf",
            platformFallback = PlatformFamily.SANS,
        ),
        FontOption(
            key = "CARLITO",
            labelUk = "Carlito (м’який без засічок)",
            labelEn = "Carlito (Soft Sans)",
            regularAsset = "fonts/Carlito-Regular.ttf",
            boldAsset = "fonts/Carlito-Bold.ttf",
            platformFallback = PlatformFamily.SANS,
        ),
        FontOption(
            key = "NOTO_SANS",
            labelUk = "Noto Sans (сучасний)",
            labelEn = "Noto Sans (Modern)",
            regularAsset = "fonts/NotoSans-Regular.ttf",
            boldAsset = "fonts/NotoSans-Bold.ttf",
            platformFallback = PlatformFamily.SANS,
        ),
        FontOption(
            key = "DEJAVU_SANS",
            labelUk = "DejaVu Sans (широкий)",
            labelEn = "DejaVu Sans (Wide)",
            regularAsset = "fonts/DejaVuSans.ttf",
            boldAsset = "fonts/DejaVuSans-Bold.ttf",
            platformFallback = PlatformFamily.SANS,
        ),
        FontOption(
            key = "NOTO_MONO",
            labelUk = "Noto Sans Mono (моноширинний)",
            labelEn = "Noto Sans Mono (Monospace)",
            regularAsset = "fonts/NotoSansMono-Regular.ttf",
            boldAsset = "fonts/NotoSansMono-Bold.ttf",
            platformFallback = PlatformFamily.MONO,
        ),
    )

    val PLATFORM_OPTIONS: List<FontOption> = listOf(
        FontOption(
            key = PlatformFamily.SANS.key,
            labelUk = "Системний без засічок (Sans)",
            labelEn = "System Sans-Serif",
            regularAsset = null,
            boldAsset = null,
            platformFallback = PlatformFamily.SANS,
        ),
        FontOption(
            key = PlatformFamily.SERIF.key,
            labelUk = "Системний із засічками (Serif)",
            labelEn = "System Serif",
            regularAsset = null,
            boldAsset = null,
            platformFallback = PlatformFamily.SERIF,
        ),
        FontOption(
            key = PlatformFamily.MONO.key,
            labelUk = "Системний моноширинний (Mono)",
            labelEn = "System Monospace",
            regularAsset = null,
            boldAsset = null,
            platformFallback = PlatformFamily.MONO,
        ),
    )

    private val BY_KEY: Map<String, FontOption> = (BUNDLED_CANDIDATES + PLATFORM_OPTIONS).associateBy { it.key }

    fun pickerSample(isEnglish: Boolean): String = if (isEnglish) {
        "Clear reading every day · $UKRAINIAN_GLYPH_SAMPLE"
    } else {
        "Плавне читання щодня · $UKRAINIAN_GLYPH_SAMPLE"
    }

    fun previewSample(isEnglish: Boolean): String = if (isEnglish) {
        "Skill II «Feast»: Level 3 rabbits could barely scratch it now — $UKRAINIAN_GLYPH_SAMPLE."
    } else {
        "Навичка II «Бенкет»: Зайці 3-го рівня тепер ледве могли подряпати її — $UKRAINIAN_GLYPH_SAMPLE."
    }

    /**
     * Returns only bundled families whose regular font file is actually packaged offline,
     * followed by the three platform options. Prevents silent system fallbacks from appearing
     * as distinct bundled families.
     */
    fun availableOptions(packagedFontFiles: Set<String>): List<FontOption> =
        BUNDLED_CANDIDATES.filter { it.regularFileName in packagedFontFiles } + PLATFORM_OPTIONS

    fun platformFamilyOf(familyKey: String): PlatformFamily = when {
        familyKey.contains("SERIF") -> PlatformFamily.SERIF
        familyKey.contains("MONO") -> PlatformFamily.MONO
        else -> PlatformFamily.SANS
    }

    fun platformFontKey(familyKey: String): String = platformFamilyOf(familyKey).key

    fun effectiveFontKey(savedKey: String, availableKeys: Set<String>): String =
        if (savedKey in availableKeys) savedKey else platformFontKey(savedKey)

    fun cacheKey(familyKey: String, bold: Boolean): String = "$familyKey:${if (bold) "bold" else "regular"}"

    /**
     * Resolves a font family key into a typeface:
     * - Platform keys (`SANS`, `SERIF`, `MONO`) always resolve to platform typefaces.
     * - Bundled keys load their packaged regular/bold asset; if a bundled family lacks a separate
     *   bold file, bold is synthesized from the loaded regular bundled typeface so bold text stays
     *   in the advertised family rather than silently falling back to a system font.
     */
    fun <T> resolveFace(
        familyKey: String,
        bold: Boolean,
        loadAsset: (String) -> T?,
        synthesizeBold: (T) -> T,
        platformFace: (PlatformFamily, Boolean) -> T,
    ): T {
        val option = BY_KEY[familyKey]
        if (option == null || !option.isBundled) {
            return platformFace(platformFamilyOf(familyKey), bold)
        }
        if (bold && option.boldAsset != null) {
            loadAsset(option.boldAsset)?.let { return it }
        }
        val regular = option.regularAsset?.let(loadAsset)
        if (regular != null) {
            return if (bold) synthesizeBold(regular) else regular
        }
        return platformFace(option.platformFallback, bold)
    }

    /**
     * Preserves embedded EPUB font precedence whenever [overrideBookFont] is false and
     * a [bookFace] is present.
     */
    fun <T> resolveEffectiveFace(
        overrideBookFont: Boolean,
        bookFace: T?,
        resolvePreferred: () -> T,
    ): T = if (!overrideBookFont && bookFace != null) bookFace else resolvePreferred()

    /**
     * Builds font picker rows where every row (selected and unselected) renders both its family
     * name and sample subtitle in its own resolved typeface.
     */
    fun <T> buildPickerRows(
        packagedFontFiles: Set<String>,
        savedFontKey: String,
        isEnglish: Boolean,
        resolveTypeface: (String) -> T,
    ): List<FontPickerRow<T>> {
        val options = availableOptions(packagedFontFiles)
        val activeKey = effectiveFontKey(savedFontKey, options.mapTo(HashSet()) { it.key })
        val sample = pickerSample(isEnglish)
        return options.map { option ->
            val tf = resolveTypeface(option.key)
            FontPickerRow(
                key = option.key,
                title = option.label(isEnglish),
                subtitle = sample,
                checked = option.key == activeKey,
                titleTypeface = tf,
                subtitleTypeface = tf,
            )
        }
    }
}
