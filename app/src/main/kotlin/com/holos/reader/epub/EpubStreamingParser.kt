package com.holos.reader.epub

import java.io.File
import java.net.URLDecoder
import java.util.zip.ZipFile

/**
 * High-performance O(N) EPUB 3 / EPUB 2 parser designed to handle massive 6,000+ chapter
 * web novels in milliseconds with low memory overhead:
 * - Single-pass tag scanner for OPF manifest & spine (no catastrophic regex backtracking on 10 MB OPF)
 * - Full EPUB 3 Navigation Document (<nav epub:type="toc">) + EPUB 2 NCX fallback
 * - Rich XHTML block parser preserving bold, italic, underline, strikethrough, code, sup/sub,
 *   headings h1-h6, blockquotes, lists, tables, footnotes (<aside epub:type="footnote">),
 *   horizontal rules, <figure>/<figcaption>, <img>, and SVG <image>
 */
object EpubStreamingParser {

    private val RE_SCRIPT_STYLE = Regex(
        """<(script|style|head|math|noscript)\b[^>]*>.*?</\1>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val RE_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val RE_NUMERIC_ENTITY = Regex("""&#(x?[0-9a-fA-F]+);""")
    private val RE_WS = Regex("""[\s\u00A0]+""")
    private const val NS_OCF = "urn:oasis:names:tc:opendocument:xmlns:container"
    private const val NS_OPF = "http://www.idpf.org/2007/opf"
    private const val NS_DC = "http://purl.org/dc/elements/1.1/"
    private val LEGACY_OPF_NAMESPACES = setOf(
        "http://www.idpf.org/opf/2007/opf",
        "http://www.idpf.org/opf",
    )
    private const val NS_XML = "http://www.w3.org/XML/1998/namespace"
    private const val NS_XMLNS = "http://www.w3.org/2000/xmlns/"

    fun parsePackage(epubFile: File): ParsedEpubMeta =
        ZipFile(epubFile).use { zip -> parsePackage(zip, epubFile.nameWithoutExtension) }

    fun parsePackage(zip: ZipFile, fallbackTitle: String = "EPUB"): ParsedEpubMeta {
        run {
            val containerXml = readEntryText(zip, "META-INF/container.xml")
                ?: throw IllegalArgumentException("Invalid EPUB: missing META-INF/container.xml")
            val (opfPath, renditionRootfiles) = resolveContainerRootfiles(zip, containerXml)
                ?: throw IllegalArgumentException("Invalid EPUB: rootfile not found in container.xml")

            val opfXml = readEntryText(zip, opfPath)
                ?: throw IllegalArgumentException("Invalid EPUB: missing OPF at $opfPath")
            val opfDir = parentDir(opfPath)

            // Single forward XML-aware, namespace-scoped pass over OPF for package, metadata, manifest, and spine (#670, #748).
            val scope = XmlNamespaceScope()
            val elementStack = ArrayDeque<String>(16)
            var allowNamespaceLess = true
            var packageAttrs = ""
            var seenPackage = false
            var metadataSectionDepth = 0
            var seenMetadata = false
            var manifestSectionDepth = 0
            var seenManifest = false
            var manifestClosed = false
            var spineSectionDepth = 0
            var seenSpine = false
            var spineClosed = false
            var spineAttrs = ""

            val refinesById = HashMap<String, MutableMap<String, String>>()
            val roleRefinesById = HashMap<String, MutableList<String>>()
            val collections = ArrayList<String>()
            val collectionEntries = ArrayList<Pair<String?, String>>()
            var calibreSeries: String? = null
            var calibreSeriesIndex: String? = null
            var epub2CoverId: String? = null
            val accessModes = ArrayList<String>()
            val accessModeSufficient = ArrayList<String>()
            val accessibilityFeatures = ArrayList<String>()
            val accessibilityHazards = ArrayList<String>()
            val accessibilitySummaries = ArrayList<String>()
            val conformsTo = ArrayList<String>()
            val certifiedBy = ArrayList<String>()
            var renditionLayout = RenditionLayout.REFLOWABLE
            var renditionOrientation = RenditionOrientation.AUTO
            var renditionSpread = RenditionSpread.AUTO
            var renditionViewport: FixedViewport? = null
            fun recordRenditionProperty(propLower: String, rawValue: String) {
                when (propLower) {
                    "rendition:layout" -> RenditionLayout.parse(rawValue)?.let { renditionLayout = it }
                    "rendition:orientation" -> RenditionOrientation.parse(rawValue)?.let { renditionOrientation = it }
                    "rendition:spread" -> RenditionSpread.parse(rawValue)?.let { renditionSpread = it }
                    "rendition:viewport" -> EpubFixedLayout.parseViewportContent(rawValue)?.let { renditionViewport = it }
                }
            }
            fun addUnique(target: MutableList<String>, raw: String) {
                val clean = decodeEntities(raw).trim()
                if (clean.isNotEmpty() && target.none { it.equals(clean, ignoreCase = true) }) {
                    target.add(clean)
                }
            }
            fun recordA11yProperty(propLower: String, rawValue: String) {
                when (propLower) {
                    "schema:accessmode", "accessmode" -> addUnique(accessModes, rawValue)
                    "schema:accessmodesufficient", "accessmodesufficient" -> addUnique(accessModeSufficient, rawValue)
                    "schema:accessibilityfeature", "accessibilityfeature" -> addUnique(accessibilityFeatures, rawValue)
                    "schema:accessibilityhazard", "accessibilityhazard" -> addUnique(accessibilityHazards, rawValue)
                    "schema:accessibilitysummary", "accessibilitysummary" -> addUnique(accessibilitySummaries, rawValue)
                    "dcterms:conformsto", "conformsto" -> addUnique(conformsTo, rawValue)
                    "a11y:certifiedby", "certifiedby" -> addUnique(certifiedBy, rawValue)
                }
            }

            val titleEntries = ArrayList<Pair<String?, String>>(2)
            val creatorEntries = ArrayList<Triple<String?, String?, String>>(2)
            val contributorEntries = ArrayList<Triple<String?, String?, String>>(2)
            var descriptionText: String? = null
            val languages = ArrayList<String>(2)
            val identifierEntries = ArrayList<Pair<String?, String>>(2)

            val manifest = HashMap<String, ManifestEntry>(1024)
            var coverHref: String? = null
            var navHref: String? = null
            var ncxHref: String? = null
            val spineItemRefAttrs = ArrayList<String>(256)

            class PendingMeta(val depth: Int, val attrs: String, val bodyStart: Int)
            class PendingDc(val kind: String, val depth: Int, val id: String?, val roleAttr: String?, val bodyStart: Int)
            var pendingMeta: PendingMeta? = null
            var pendingDc: PendingDc? = null

            fun handleMetaOpenAttrs(attrs: String) {
                val name = fastAttr(attrs, "name")?.trim()?.lowercase() ?: return
                val content = fastAttr(attrs, "content")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() } ?: return
                if (name == "calibre:series" && calibreSeries == null) {
                    calibreSeries = content
                } else if (name == "calibre:series_index" && calibreSeriesIndex == null) {
                    calibreSeriesIndex = content
                } else if (name == "cover") {
                    if (epub2CoverId == null) epub2CoverId = content
                } else {
                    recordA11yProperty(name, content)
                    recordRenditionProperty(name, content)
                }
            }

            fun finalizePendingDepth(poppedDepth: Int, tagStart: Int) {
                val meta = pendingMeta
                if (meta != null && meta.depth == poppedDepth) {
                    pendingMeta = null
                    val prop = fastAttr(meta.attrs, "property")?.trim()?.lowercase()
                    val value = extractXmlTextContent(opfXml.substring(meta.bodyStart, tagStart)).takeIf { it.isNotEmpty() }
                    if (prop != null && value != null) {
                        val refines = fastAttr(meta.attrs, "refines")?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() }
                        if (refines != null) {
                            if (prop == "role") {
                                roleRefinesById.getOrPut(refines) { ArrayList(2) }.add(value)
                            }
                            val map = refinesById.getOrPut(refines) { HashMap() }
                            map.putIfAbsent(prop, value)
                        } else if (prop == "belongs-to-collection") {
                            collections.add(value)
                            val idAttr = fastAttr(meta.attrs, "id")?.trim()?.takeIf { it.isNotEmpty() }
                            collectionEntries.add(idAttr to value)
                        } else {
                            recordA11yProperty(prop, value)
                            recordRenditionProperty(prop, value)
                        }
                    }
                }
                val dc = pendingDc
                if (dc != null && dc.depth == poppedDepth) {
                    pendingDc = null
                    val text = extractXmlTextContent(opfXml.substring(dc.bodyStart, tagStart))
                    if (text.isNotEmpty()) {
                        when (dc.kind) {
                            "title" -> titleEntries.add(dc.id to text)
                            "creator" -> creatorEntries.add(Triple(dc.id, dc.roleAttr, text))
                            "contributor" -> contributorEntries.add(Triple(dc.id, dc.roleAttr, text))
                            "description" -> if (descriptionText == null) descriptionText = text
                            "language" -> {
                                val trimmed = text.trim()
                                if (trimmed.isNotEmpty()) languages.add(trimmed)
                            }
                            "identifier" -> identifierEntries.add(dc.id to text)
                        }
                    }
                }
                if (metadataSectionDepth == poppedDepth) metadataSectionDepth = 0
                if (manifestSectionDepth == poppedDepth) {
                    manifestSectionDepth = 0
                    manifestClosed = true
                }
                if (spineSectionDepth == poppedDepth) {
                    spineSectionDepth = 0
                    spineClosed = true
                }
            }

            forEachXmlTagEvent(opfXml, 0, opfXml.length) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, tagStart, tagEnd ->
                val rawName = opfXml.substring(nameStart, nameEnd)
                if (isClosing) {
                    val idx = elementStack.lastIndexOf(rawName)
                    if (idx >= 0) {
                        while (elementStack.size > idx) {
                            val poppedDepth = elementStack.size
                            finalizePendingDepth(poppedDepth, tagStart)
                            elementStack.removeLast()
                            scope.popElement()
                        }
                    }
                    return@forEachXmlTagEvent
                }

                val rawAttrs = if (attrsEnd > nameEnd) opfXml.substring(nameEnd, attrsEnd) else ""
                scope.pushElement(rawAttrs)
                elementStack.addLast(rawName)
                val currentDepth = elementStack.size
                val (uri, local, prefix) = scope.resolveElement(rawName)

                if (!seenPackage) {
                    val rootAllowNsLess = !scope.hasAnyDeclaration
                    if (isOpfElement(uri, prefix, local, "package", rootAllowNsLess)) {
                        seenPackage = true
                        allowNamespaceLess = rootAllowNsLess
                        packageAttrs = rawAttrs
                    }
                } else if (metadataSectionDepth > 0) {
                    when {
                        isOpfElement(uri, prefix, local, "meta", allowNamespaceLess) -> {
                            handleMetaOpenAttrs(rawAttrs)
                            if (!isSelfClosing && pendingMeta == null && fastAttr(rawAttrs, "property") != null) {
                                pendingMeta = PendingMeta(currentDepth, rawAttrs, tagEnd)
                            }
                        }
                        isOpfElement(uri, prefix, local, "link", allowNamespaceLess) -> {
                            val rel = fastAttr(rawAttrs, "rel")?.trim()?.lowercase()
                            val href = fastAttr(rawAttrs, "href")?.trim()?.takeIf { it.isNotEmpty() }
                            if (rel != null && href != null && (hasToken(rel, "dcterms:conformsto") || hasToken(rel, "conformsto"))) {
                                addUnique(conformsTo, href)
                            }
                        }
                        pendingDc == null && !isSelfClosing -> {
                            val dcKind = when {
                                isDcElement(uri, prefix, local, "title", allowNamespaceLess) -> "title"
                                isDcElement(uri, prefix, local, "creator", allowNamespaceLess) -> "creator"
                                isDcElement(uri, prefix, local, "contributor", allowNamespaceLess) -> "contributor"
                                isDcElement(uri, prefix, local, "description", allowNamespaceLess) -> "description"
                                isDcElement(uri, prefix, local, "language", allowNamespaceLess) -> "language"
                                isDcElement(uri, prefix, local, "identifier", allowNamespaceLess) -> "identifier"
                                else -> null
                            }
                            if (dcKind != null) {
                                val id = fastAttr(rawAttrs, "id")?.trim()?.takeIf { it.isNotEmpty() }
                                val roleAttr = if (dcKind == "creator" || dcKind == "contributor") {
                                    resolveOpfRoleAttr(rawAttrs, scope, allowNamespaceLess)
                                } else {
                                    null
                                }
                                pendingDc = PendingDc(dcKind, currentDepth, id, roleAttr, tagEnd)
                            }
                        }
                    }
                } else if (manifestSectionDepth > 0 && spineSectionDepth == 0 && !manifestClosed &&
                    isOpfElement(uri, prefix, local, "item", allowNamespaceLess)
                ) {
                    val id = fastAttr(rawAttrs, "id")
                    val href = fastAttr(rawAttrs, "href")?.let { splitRawHref(it).first }
                    if (id != null && href != null) {
                        val mt = fastAttr(rawAttrs, "media-type") ?: ""
                        val props = fastAttr(rawAttrs, "properties") ?: ""
                        val fallback = fastAttr(rawAttrs, "fallback")?.trim()?.takeIf { it.isNotEmpty() }
                        val mediaOverlay = fastAttr(rawAttrs, "media-overlay")?.trim()?.takeIf { it.isNotEmpty() }
                        manifest[id] = ManifestEntry(id, href, mt, fallback, mediaOverlay)
                        if (props.isNotEmpty()) {
                            if (coverHref == null && hasToken(props, "cover-image")) coverHref = href
                            if (navHref == null && hasToken(props, "nav")) navHref = href
                        }
                        if (ncxHref == null && (mt.equals("application/x-dtbncx+xml", ignoreCase = true) || href.endsWith(".ncx", ignoreCase = true))) {
                            ncxHref = href
                        }
                    }
                } else if (spineSectionDepth > 0 && !spineClosed &&
                    isOpfElement(uri, prefix, local, "itemref", allowNamespaceLess)
                ) {
                    spineItemRefAttrs.add(rawAttrs)
                } else {
                    when {
                        !seenMetadata && isOpfElement(uri, prefix, local, "metadata", allowNamespaceLess) -> {
                            seenMetadata = true
                            if (!isSelfClosing) metadataSectionDepth = currentDepth
                        }
                        !seenManifest && !manifestClosed && spineSectionDepth == 0 &&
                            isOpfElement(uri, prefix, local, "manifest", allowNamespaceLess) -> {
                            seenManifest = true
                            if (isSelfClosing) manifestClosed = true else manifestSectionDepth = currentDepth
                        }
                        !seenSpine && !spineClosed &&
                            isOpfElement(uri, prefix, local, "spine", allowNamespaceLess) -> {
                            seenSpine = true
                            spineAttrs = rawAttrs
                            if (isSelfClosing) spineClosed = true else spineSectionDepth = currentDepth
                        }
                    }
                }

                if (isSelfClosing) {
                    elementStack.removeLast()
                    scope.popElement()
                }
            }

            val uniqueIdAttr = fastAttr(packageAttrs, "unique-identifier")?.trim()?.takeIf { it.isNotEmpty() }
            val preferredSeriesEntry = collectionEntries.firstOrNull { (idAttr, _) ->
                idAttr != null && refinesById[idAttr]?.get("collection-type").equals("series", ignoreCase = true)
            } ?: collectionEntries.firstOrNull { (idAttr, _) ->
                val ctype = idAttr?.let { refinesById[it]?.get("collection-type")?.trim() }
                ctype.isNullOrEmpty()
            }
            val parsedSeriesName = preferredSeriesEntry?.second ?: calibreSeries
            val parsedSeriesIndex = if (preferredSeriesEntry != null) {
                preferredSeriesEntry.first
                    ?.let { refinesById[it]?.get("group-position") }
                    ?.let { SeriesIndexFormatter.parse(it) }
                    ?: if (calibreSeries != null && calibreSeries.equals(preferredSeriesEntry.second, ignoreCase = true)) {
                        SeriesIndexFormatter.parse(calibreSeriesIndex)
                    } else {
                        null
                    }
            } else if (calibreSeries != null) {
                SeriesIndexFormatter.parse(calibreSeriesIndex)
            } else {
                null
            }
            val publicationAccessibility = PublicationAccessibilityMetadata(
                accessModes = accessModes,
                accessModeSufficient = accessModeSufficient,
                accessibilityFeatures = accessibilityFeatures,
                accessibilityHazards = accessibilityHazards,
                accessibilitySummary = accessibilitySummaries.joinToString("\n\n").takeIf { it.isNotBlank() },
                conformsTo = conformsTo,
                certifiedBy = certifiedBy,
            )

            // Titles (prefer EPUB 3 title-type="main", preserve alternate titles)
            val mainTitleIdx = titleEntries.indexOfFirst { (id, _) ->
                id != null && refinesById[id]?.get("title-type").equals("main", ignoreCase = true)
            }.let { if (it >= 0) it else 0 }
            val title = titleEntries.getOrNull(mainTitleIdx)?.second ?: fallbackTitle
            val alternateTitles = titleEntries.mapIndexedNotNull { idx, (_, text) ->
                if (idx == mainTitleIdx) null else text
            }

            // Creators & contributors (preserve OPF 2 opf:role and ordered EPUB 3 refines roles; #662, #678)
            fun isAuthorRole(role: String?): Boolean =
                role.equals("aut", ignoreCase = true) || role.equals("author", ignoreCase = true)
            fun rolesFor(id: String?, roleAttr: String?): List<String> = buildList {
                if (roleAttr != null) add(roleAttr)
                if (id != null) {
                    roleRefinesById[id]?.forEach { raw ->
                        val trimmed = raw.trim()
                        if (trimmed.isNotEmpty()) add(trimmed)
                    }
                }
            }
            fun toContributor(entry: Triple<String?, String?, String>): ContributorEntry {
                val (id, roleAttr, text) = entry
                val primaryRole = rolesFor(id, roleAttr).firstOrNull()
                return ContributorEntry(name = text, role = primaryRole)
            }
            val creators = creatorEntries.map(::toContributor)
            val contributors = creators + contributorEntries.map(::toContributor)
            val author = creatorEntries.firstOrNull { (id, roleAttr, _) ->
                rolesFor(id, roleAttr).any(::isAuthorRole)
            }?.third
                ?: creators.firstOrNull { it.role.isNullOrBlank() }?.name
                ?: "Невідомий автор"

            val description = descriptionText ?: ""
            val language = languages.firstOrNull() ?: "uk"
            val identifiers = identifierEntries.map { it.second }
            val uniqueIdentifier = uniqueIdAttr?.let { targetId ->
                identifierEntries.firstOrNull { it.first == targetId }?.second
            } ?: identifiers.firstOrNull()

            // EPUB 2 <meta name="cover" content="id"/> fallback
            if (coverHref == null && epub2CoverId != null) {
                coverHref = manifest[epub2CoverId]?.href
            }
            val coverPath = coverHref?.let { resolvePath(opfDir, it) }

            // Resolve active <spine> direction and live <itemref>s collected in the single OPF pass (#184, #748)
            val rawPageProgression = fastAttr(spineAttrs, "page-progression-direction")
            val renditionPageProgression = PageProgressionDirection.parse(rawPageProgression)
            val pageProgressionDirection = when (rawPageProgression?.trim()?.lowercase()) {
                "rtl" -> TextDirectionHint.RTL
                "ltr" -> TextDirectionHint.LTR
                else -> TextDirectionHint.AUTO
            }

            val spine = ArrayList<SpineItem>(spineItemRefAttrs.size.coerceAtLeast(16))
            val spineIndexByHref = HashMap<String, Int>(512)
            val spineIndexByHrefLower = HashMap<String, Int>(512)
            val spineLinearByHref = HashMap<String, Boolean>(512)
            val fallbackResolutions = LinkedHashMap<String, String>()
            val fallbackCycles = ArrayList<String>()
            val missingFallbacks = ArrayList<String>()

            fun registerSpineHref(hrefPath: String, idx: Int, isLinear: Boolean) {
                // #36 + #40: keep FIRST linear occurrence per exact href; retain non-linear items for explicit TOC links
                val prevLinear = spineLinearByHref[hrefPath]
                if (prevLinear == null || (!prevLinear && isLinear)) {
                    spineIndexByHref[hrefPath] = idx
                    spineLinearByHref[hrefPath] = isLinear
                }
                val lower = hrefPath.lowercase()
                if (!spineIndexByHrefLower.containsKey(lower)) {
                    spineIndexByHrefLower[lower] = idx
                }
            }

            for (attrs in spineItemRefAttrs) {
                val idref = fastAttr(attrs, "idref") ?: continue
                val isLinear = !fastAttr(attrs, "linear").equals("no", ignoreCase = true)
                val itemrefOverride = EpubFixedLayout.parseSpineProperties(fastAttr(attrs, "properties"))
                val item = manifest[idref] ?: continue
                val effectiveItem = resolveManifestFallback(
                    start = item,
                    manifest = manifest,
                    fallbackResolutions = fallbackResolutions,
                    fallbackCycles = fallbackCycles,
                    missingFallbacks = missingFallbacks,
                )
                val resolved = resolvePath(opfDir, effectiveItem.href)
                val moId = effectiveItem.mediaOverlay ?: item.mediaOverlay
                val moHref = moId?.let { manifest[it]?.href }?.let { resolvePath(opfDir, it) }
                val idx = spine.size
                spine.add(
                    SpineItem(
                        index = idx,
                        id = item.id,
                        href = resolved,
                        mediaType = effectiveItem.mediaType,
                        linear = isLinear,
                        mediaOverlayId = moId,
                        mediaOverlayHref = moHref,
                        renditionOverride = itemrefOverride,
                    ),
                )
                registerSpineHref(resolved, idx, isLinear)
                if (effectiveItem.href != item.href) {
                    registerSpineHref(resolvePath(opfDir, item.href), idx, isLinear)
                }
            }

            // Parse TOC (EPUB 3 nav -> EPUB 2 NCX -> spine fallback)
            var toc: List<TocEntry> = emptyList()
            var pageList: List<PrintPageEntry> = emptyList()
            var landmarks: List<LandmarkEntry> = emptyList()
            navHref?.let { nh ->
                val navPath = resolvePath(opfDir, nh)
                readEntryText(zip, navPath)?.let { navHtml ->
                    toc = parseEpub3NavFast(navHtml, navPath, spineIndexByHref, spineIndexByHrefLower)
                    pageList = parseEpub3PageListFast(navHtml, navPath, spineIndexByHref, spineIndexByHrefLower)
                    landmarks = parseEpub3LandmarksFast(navHtml, navPath, spineIndexByHref, spineIndexByHrefLower)
                }
            }
            if (toc.isEmpty() || pageList.isEmpty()) {
                ncxHref?.let { nxh ->
                    val ncxPath = resolvePath(opfDir, nxh)
                    readEntryText(zip, ncxPath)?.let { ncxXml ->
                        val ncxDir = parentDir(ncxPath)
                        if (toc.isEmpty()) {
                            toc = parseNcxFast(ncxXml, ncxDir, spineIndexByHref, spineIndexByHrefLower)
                        }
                        if (pageList.isEmpty()) {
                            pageList = parseNcxPageListFast(ncxXml, ncxDir, spineIndexByHref, spineIndexByHrefLower)
                        }
                    }
                }
            }
            if (toc.isEmpty()) {
                toc = spine.map { TocEntry("Розділ ${it.index + 1}", it.href, it.index, generatedTitle = true) }
            }

            // Detect META-INF/encryption.xml (distinguishing DRM from standard font obfuscation, #184/#206)
            val encryptionXml = readEntryText(zip, "META-INF/encryption.xml")
            val drmEntries = if (encryptionXml != null) parseDrmProtectedEntries(encryptionXml) else emptyList()

            return ParsedEpubMeta(
                // Already decoded once during OPF tag extraction; do not decode a second time.
                title = title.trim(),
                author = author.trim(),
                description = description.trim(),
                language = language.trim(),
                coverEntryPath = coverPath,
                spine = spine,
                toc = toc,
                pageList = pageList,
                landmarks = landmarks,
                identifiers = identifiers,
                uniqueIdentifier = uniqueIdentifier,
                alternateTitles = alternateTitles,
                contributors = contributors,
                languages = languages,
                collections = collections,
                seriesName = parsedSeriesName,
                seriesIndex = parsedSeriesIndex,
                diagnostics = PackageDiagnostics(
                    selectedRootfile = opfPath,
                    renditionRootfiles = renditionRootfiles,
                    fallbackResolutions = fallbackResolutions,
                    fallbackCycles = fallbackCycles,
                    missingFallbacks = missingFallbacks,
                    hasEncryptionXml = encryptionXml != null,
                    drmProtectedEntries = drmEntries,
                ),
                accessibility = publicationAccessibility,
                rendition = RenditionMetadata(
                    layout = renditionLayout,
                    orientation = renditionOrientation,
                    spread = renditionSpread,
                    pageProgressionDirection = renditionPageProgression,
                    viewport = renditionViewport,
                ),
                pageProgressionDirection = pageProgressionDirection,
            )
        }
    }

    const val PARSER_VERSION: Int = 3

    fun parseChapterBlocks(zip: ZipFile, spineItem: SpineItem): List<ReaderBlock> =
        parseChapterWithAnchors(zip, spineItem).blocks

    /**
     * When chapter 0 is blank (no embedded image and no speakable text — e.g. an empty
     * or CSS-only cover wrapper page) and the EPUB package declares a cover image,
     * synthesize a clickable non-decorative [BlockType.IMAGE] block for that cover.
     * Chapters that already contain an image or readable text are returned unchanged
     * so existing block indices (bookmarks, annotations, search hits) never shift.
     */
    fun applyEmptyFirstChapterCoverFallback(
        blocks: List<ReaderBlock>,
        chapterIndex: Int,
        coverEntryPath: String?,
        bookTitle: String,
    ): List<ReaderBlock> {
        if (chapterIndex != 0) return blocks
        val cover = coverEntryPath?.trim()?.takeIf { it.isNotEmpty() } ?: return blocks
        if (blocks.any { it.type == BlockType.IMAGE } || blocks.any { it.isSpeakable }) return blocks
        return listOf(
            ReaderBlock(
                index = 0,
                type = BlockType.IMAGE,
                text = bookTitle.trim(),
                imageEntryPath = cover,
                isDecorativeImage = false,
            ),
        )
    }

    fun parseChapterWithAnchors(zip: ZipFile, spineItem: SpineItem): ParsedChapter {
        val isSvgSpine = spineItem.mediaType.equals("image/svg+xml", ignoreCase = true) ||
            spineItem.href.endsWith(".svg", ignoreCase = true)
        val isRasterImageSpine = !isSvgSpine && spineItem.mediaType.startsWith("image/", ignoreCase = true)
        if (isRasterImageSpine) {
            val hasEntry = extractEntryBytes(zip, spineItem.href) != null
            if (!hasEntry) return ParsedChapter(emptyList(), emptyMap(), missingResource = true)
            val block = ReaderBlock(
                index = 0,
                type = BlockType.IMAGE,
                text = "",
                imageEntryPath = spineItem.href,
                isDecorativeImage = false,
            )
            return ParsedChapter(blocks = listOf(block), anchorToBlock = emptyMap())
        }
        val html = readEntryText(zip, spineItem.href) ?: return ParsedChapter(emptyList(), emptyMap(), missingResource = true)
        if (isSvgSpine) {
            val desc = EpubSvgAndImageHelper.extractSvgAccessibleDescription(html)
            val block = ReaderBlock(
                index = 0,
                type = BlockType.IMAGE,
                text = desc,
                imageEntryPath = spineItem.href,
                isDecorativeImage = false,
            )
            return ParsedChapter(blocks = listOf(block), anchorToBlock = emptyMap())
        }
        val chapterDir = parentDir(spineItem.href)
        val externalCss = ArrayList<String>(2)
        for (href in extractLinkedStylesheetHrefs(html)) {
            val resolved = resolvePath(chapterDir, href)
            val cssText = readEntryText(zip, resolved)
            if (!cssText.isNullOrBlank()) {
                externalCss.add(cssText)
            }
        }
        val encXml = readEntryText(zip, "META-INF/encryption.xml")
        val hasFontObfuscation = encXml != null && (
            encXml.contains("http://www.idpf.org/2008/embedding", ignoreCase = true) ||
                encXml.contains("http://ns.adobe.com/pdf/enc#RC", ignoreCase = true)
            )
        return parseHtmlToRichBlocksWithAnchors(
            rawHtml = html,
            chapterDir = chapterDir,
            externalCss = externalCss,
            hasFontObfuscation = hasFontObfuscation,
        )
    }

    private fun extractLinkedStylesheetHrefs(rawHtml: String): List<String> {
        val headEnd = rawHtml.indexOf("</head>", ignoreCase = true).let { if (it > 0) it else minOf(rawHtml.length, 8192) }
        val headChunk = rawHtml.substring(0, headEnd)
        val out = ArrayList<String>(2)
        scanTags(headChunk, 0, headChunk.length, "link") { attrs ->
            val rel = fastAttr(attrs, "rel")?.trim()?.lowercase().orEmpty()
            if (rel.split(Regex("\\s+")).any { it == "stylesheet" }) {
                val rawHref = fastAttr(attrs, "href")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() }
                if (rawHref != null && !rawHref.startsWith("http://", ignoreCase = true) && !rawHref.startsWith("https://", ignoreCase = true)) {
                    val localPath = splitRawHref(rawHref).first.takeIf { it.isNotEmpty() }
                    if (localPath != null) out.add(localPath)
                }
            }
        }
        return out
    }

    private fun extractEmbeddedStyleBlocks(rawHtml: String): List<String> {
        val out = ArrayList<String>(2)
        var pos = 0
        while (pos < rawHtml.length) {
            val start = rawHtml.indexOf("<style", pos, ignoreCase = true)
            if (start < 0) break
            val gt = rawHtml.indexOf('>', start + 6)
            if (gt < 0) break
            val close = rawHtml.indexOf("</style>", gt + 1, ignoreCase = true)
            if (close < 0) break
            val css = rawHtml.substring(gt + 1, close).trim()
            if (css.isNotEmpty()) out.add(css)
            pos = close + 8
        }
        return out
    }

    fun parseChapterBlocks(epubFile: File, spineItem: SpineItem): List<ReaderBlock> {
        return ZipFile(epubFile).use { zip -> parseChapterBlocks(zip, spineItem) }
    }

    /**
     * Parses XHTML/HTML chapter into structured [ReaderBlock]s with full inline span preservation
     * (bold, italic, underline, strikethrough, code, sup/sub), tables, lists, captions, footnotes, and images.
     */
    fun parseHtmlToRichBlocks(rawHtml: String, chapterDir: String = ""): List<ReaderBlock> =
        parseHtmlToRichBlocksWithAnchors(rawHtml, chapterDir).blocks

    /**
     * Single-pass ordered streaming XHTML/HTML event parser (#1, #2):
     * - Preserves inter-element text (`<body>Intro<section>Before<p>Middle</p>After</section>Outro</body>`)
     * - Flushes pending text before inline images (`<p>Before<img/>After</p>`) in exact document order
     * - Splits nested block elements (`<blockquote><p>One</p><p>Two</p></blockquote>`) cleanly
     * - Builds a per-chapter [ParsedChapter.anchorToBlock] map capturing nested, section, inline,
     *   image, and empty-element `id`/`name` anchors mapped to their target visible block.
     */
    fun parseHtmlToRichBlocksWithAnchors(
        rawHtml: String,
        chapterDir: String = "",
        externalCss: List<String> = emptyList(),
        hasFontObfuscation: Boolean = false,
    ): ParsedChapter {
        val allCssSources = ArrayList<String>(externalCss.size + 2)
        allCssSources.addAll(externalCss)
        allCssSources.addAll(extractEmbeddedStyleBlocks(rawHtml))
        val stylesheet = EpubCssStylesheet.parse(allCssSources, hasFontObfuscation = hasFontObfuscation)
        val inlineUnsupportedProps = LinkedHashSet<String>(stylesheet.diagnostics.unsupportedProperties)
        var chapterHasVerticalWritingMode = stylesheet.diagnostics.hasVerticalWritingMode

        val htmlAttrs = extractOpeningTagAttrs(rawHtml, "html")
        val bodySlice = extractBodyElement(rawHtml)
        val bodyAttrs = bodySlice?.first ?: extractOpeningTagAttrs(rawHtml, "body")
        val htmlHint = EpubCssStylesheet.ElementCssHint(
            tag = "html",
            id = fastAttr(htmlAttrs, "id")?.trim()?.takeIf { it.isNotEmpty() },
            classes = parseClassSet(htmlAttrs),
        )
        val htmlStyleAttr = fastAttr(htmlAttrs, "style")
        if (EpubCssStylesheet.scanInlineUnsupported(htmlStyleAttr, inlineUnsupportedProps)) {
            chapterHasVerticalWritingMode = true
        }
        val htmlCss = stylesheet.resolveForElement(htmlHint, emptyList(), htmlStyleAttr)

        val bodyHint = EpubCssStylesheet.ElementCssHint(
            tag = "body",
            id = fastAttr(bodyAttrs, "id")?.trim()?.takeIf { it.isNotEmpty() },
            classes = parseClassSet(bodyAttrs),
        )
        val bodyStyleAttr = fastAttr(bodyAttrs, "style")
        if (EpubCssStylesheet.scanInlineUnsupported(bodyStyleAttr, inlineUnsupportedProps)) {
            chapterHasVerticalWritingMode = true
        }
        val bodyCss = stylesheet.resolveForElement(bodyHint, listOf(htmlHint), bodyStyleAttr, htmlCss.typography)

        val docLang = extractLangAttr(bodyAttrs) ?: extractLangAttr(htmlAttrs)
        val docDir = extractDirAttr(bodyAttrs) ?: bodyCss.dir ?: extractDirAttr(htmlAttrs) ?: htmlCss.dir
        val docWritingMode = if (bodyCss.typography.writingMode != WritingModeHint.HORIZONTAL_TB) {
            bodyCss.typography.writingMode
        } else {
            htmlCss.typography.writingMode
        }
        if (docWritingMode != WritingModeHint.HORIZONTAL_TB) {
            chapterHasVerticalWritingMode = true
        }

        val body = if (isSuppressedElement("body", bodyAttrs)) {
            ""
        } else if (bodySlice != null) {
            rawHtml.substring(bodySlice.second, bodySlice.third)
        } else {
            rawHtml
        }

        val blocks = ArrayList<ReaderBlock>(64)
        val anchorToBlock = LinkedHashMap<String, Int>()
        val anchorRanges = LinkedHashMap<String, AnchorTextRange>()
        val pendingAnchors = ArrayList<String>(4)

        data class OpenAnchorSpan(val tag: String, val anchorId: String, val start: Int)
        val inlineAnchorSpans = ArrayList<Triple<String, Int, Int>>(4)
        val inlineAnchorStack = ArrayDeque<OpenAnchorSpan>()

        val blockStack = ArrayList<Pair<String, BlockType>>()
        val inlineBuf = StringBuilder(256)
        val inlineSpans = ArrayList<InlineSpan>(8)
        val spanStack = ArrayDeque<Pair<SpanStyle, Int>>()

        data class ContextFrame(
            val tag: String,
            val lang: String?,
            val dir: TextDirectionHint?,
            val cssHint: EpubCssStylesheet.ElementCssHint = EpubCssStylesheet.ElementCssHint(tag),
            val typography: BlockTypographyStyle = BlockTypographyStyle(),
        )
        val contextStack = ArrayList<ContextFrame>(8)
        contextStack.add(ContextFrame("html", extractLangAttr(htmlAttrs), extractDirAttr(htmlAttrs) ?: htmlCss.dir, htmlHint, htmlCss.typography))
        contextStack.add(ContextFrame("body", docLang, docDir, bodyHint, bodyCss.typography))

        data class OpenLangSpan(val tag: String, val lang: String?, val dir: TextDirectionHint?, val start: Int)
        val inlineLangSpans = ArrayList<InlineLanguageSpan>(4)
        val inlineLangStack = ArrayDeque<OpenLangSpan>()

        data class OpenLink(val href: String, val isNoteRef: Boolean, val isBacklink: Boolean, val start: Int)
        val inlineLinks = ArrayList<InlineLink>(4)
        val linkStack = ArrayDeque<OpenLink>()

        val inlineRubySpans = ArrayList<InlineRubySpan>(4)
        var inRuby = false
        var rubyBaseStart = 0
        var inRubyRt = false
        var inRubyRp = false
        val rubyRtBuf = StringBuilder(32)

        data class ListState(val tag: String, val ordered: Boolean, var nextNumber: Int, val step: Int)
        val listStack = ArrayList<ListState>(4)

        data class LiState(val depth: Int, var pendingMarker: String?)
        val liStack = ArrayList<LiState>(4)

        data class TableGridState(
            var rowIndex: Int = -1,
            var maxCols: Int = 0,
            val activeRowSpans: MutableMap<Int, Int> = HashMap(),
            val emittedRowBlockIndices: MutableList<Int> = ArrayList(8),
        )
        val tableGridStack = ArrayDeque<TableGridState>()

        data class TableRowState(
            val rowIndex: Int = 0,
            val cells: MutableList<TableCellMetadata> = ArrayList(8),
            var inCell: Boolean = false,
            var currentCellIsHeader: Boolean = false,
            var currentCellColIndex: Int = 0,
            var currentCellRowSpan: Int = 1,
            var currentCellColSpan: Int = 1,
            var currentCellScope: String? = null,
            var currentCellHasImage: Boolean = false,
            var currentCellImagePath: String? = null,
            var currentCellImageAlt: String? = null,
            var currentCellImageDecorative: Boolean = false,
            var currentCellEmittedInFragment: Boolean = false,
            var nextColCursor: Int = 0,
            val cellParts: MutableList<String> = ArrayList(4),
            var hasHeaderCell: Boolean = false,
            var hasDataCell: Boolean = false,
        )
        val tableRowStack = ArrayDeque<TableRowState>()
        var skipUntilCloseTag: String? = null
        val imageMaps = EpubSvgAndImageHelper.parseImageMaps(body)
        var svgDepth = 0
        var svgAriaLabel: String? = null
        var svgTitleBuf: StringBuilder? = null
        var svgDescBuf: StringBuilder? = null
        var svgTitleText = ""
        var svgDescText = ""
        var svgDecorative = false

        fun currentLang(): String? = contextStack.lastOrNull()?.lang
        fun currentDir(): TextDirectionHint? = contextStack.lastOrNull()?.dir
        fun currentTypography(): BlockTypographyStyle = contextStack.lastOrNull()?.typography ?: BlockTypographyStyle()
        fun currentCssAncestors(): List<EpubCssStylesheet.ElementCssHint> = contextStack.map { it.cssHint }

        fun currentBlockType(): BlockType {
            for (k in blockStack.lastIndex downTo 0) {
                val t = blockStack[k].second
                if (t != BlockType.PARAGRAPH) return t
            }
            return BlockType.PARAGRAPH
        }

        fun bindAnchorsTo(blockIdx: Int, textLen: Int = 0): String? {
            if (pendingAnchors.isEmpty()) return null
            val first = pendingAnchors[0]
            for (a in pendingAnchors) {
                if (!anchorToBlock.containsKey(a)) {
                    anchorToBlock[a] = blockIdx
                }
                if (!anchorRanges.containsKey(a)) {
                    anchorRanges[a] = AnchorTextRange(blockIdx, 0, textLen.coerceAtLeast(0))
                }
            }
            pendingAnchors.clear()
            return first
        }

        fun emitBlock(
            type: BlockType,
            text: String,
            spans: List<InlineSpan> = emptyList(),
            imagePath: String? = null,
            isDecorativeImage: Boolean = false,
            langSpans: List<InlineLanguageSpan> = emptyList(),
            links: List<InlineLink> = emptyList(),
            listDepth: Int = 0,
            isTableHeader: Boolean = false,
            imageMapAreas: List<ImageMapArea> = emptyList(),
            blockAnchorRanges: List<Triple<String, Int, Int>> = emptyList(),
            rubySpans: List<InlineRubySpan> = emptyList(),
            tableCells: List<TableCellMetadata> = emptyList(),
            tableRowIndex: Int = -1,
            tableRowCount: Int = 0,
            tableColumnCount: Int = 0,
        ): Int {
            val idx = blocks.size
            for ((aid, s, e) in blockAnchorRanges) {
                if (!anchorToBlock.containsKey(aid)) {
                    anchorToBlock[aid] = idx
                }
                if (e > s && !anchorRanges.containsKey(aid)) {
                    anchorRanges[aid] = AnchorTextRange(idx, s, e)
                }
            }
            val primaryAnchor = bindAnchorsTo(idx, text.length)
            val typo = currentTypography()
            if (typo.writingMode != WritingModeHint.HORIZONTAL_TB) {
                chapterHasVerticalWritingMode = true
            }
            blocks.add(
                ReaderBlock(
                    index = idx,
                    type = type,
                    text = text,
                    spans = spans,
                    imageEntryPath = imagePath,
                    anchorId = primaryAnchor,
                    isDecorativeImage = isDecorativeImage,
                    lang = currentLang(),
                    dir = currentDir(),
                    langSpans = langSpans,
                    links = links,
                    listDepth = listDepth,
                    isTableHeader = isTableHeader,
                    imageMapAreas = imageMapAreas,
                    rubySpans = rubySpans,
                    tableCells = tableCells,
                    tableRowIndex = tableRowIndex,
                    tableRowCount = tableRowCount,
                    tableColumnCount = tableColumnCount,
                    typography = typo,
                )
            )
            return idx
        }

        fun flushInlineText(forceType: BlockType? = null) {
            val reopenedStyles = ArrayList<SpanStyle>(spanStack.size)
            while (spanStack.isNotEmpty()) {
                val (style, start) = spanStack.removeLast()
                if (inlineBuf.length > start) {
                    inlineSpans.add(InlineSpan(start, inlineBuf.length, style))
                }
                reopenedStyles.add(style)
            }
            val reopenedLangs = ArrayList<OpenLangSpan>(inlineLangStack.size)
            while (inlineLangStack.isNotEmpty()) {
                val open = inlineLangStack.removeLast()
                if (inlineBuf.length > open.start) {
                    inlineLangSpans.add(InlineLanguageSpan(open.start, inlineBuf.length, open.lang, open.dir))
                }
                reopenedLangs.add(open)
            }
            val reopenedLinks = ArrayList<OpenLink>(linkStack.size)
            while (linkStack.isNotEmpty()) {
                val open = linkStack.removeLast()
                if (inlineBuf.length > open.start) {
                    inlineLinks.add(InlineLink(open.start, inlineBuf.length, open.href, open.isNoteRef, open.isBacklink))
                }
                reopenedLinks.add(open)
            }
            val reopenedAnchors = ArrayList<OpenAnchorSpan>(inlineAnchorStack.size)
            while (inlineAnchorStack.isNotEmpty()) {
                val open = inlineAnchorStack.removeLast()
                if (inlineBuf.length > open.start) {
                    inlineAnchorSpans.add(Triple(open.anchorId, open.start, inlineBuf.length))
                }
                reopenedAnchors.add(open)
            }

            val rawText = inlineBuf.toString()
            val preserveWs = currentTypography().preservesSpaces
            val hasNonWs = rawText.any { !it.isWhitespace() }
            if (hasNonWs) {
                val leadTrim = if (preserveWs) {
                    // Only drop leading pure-newline separators (e.g. `<pre>\n  code`), keeping horizontal indentation
                    var idx = 0
                    while (idx < rawText.length && (rawText[idx] == '\n' || rawText[idx] == '\r')) idx++
                    idx
                } else {
                    rawText.indexOfFirst { !it.isWhitespace() }
                }
                val trailTrim = if (preserveWs) {
                    var idx = rawText.length
                    while (idx > leadTrim && (rawText[idx - 1] == '\n' || rawText[idx - 1] == '\r')) idx--
                    idx
                } else {
                    rawText.indexOfLast { !it.isWhitespace() } + 1
                }
                val trimmed = rawText.substring(leadTrim, trailTrim)
                val adjustedSpans = inlineSpans.mapNotNull { sp ->
                    val s = (sp.start - leadTrim).coerceIn(0, trimmed.length)
                    val e = (sp.end - leadTrim).coerceIn(0, trimmed.length)
                    if (e > s) InlineSpan(s, e, sp.style) else null
                }
                val adjustedLangSpans = inlineLangSpans.mapNotNull { sp ->
                    val s = (sp.start - leadTrim).coerceIn(0, trimmed.length)
                    val e = (sp.end - leadTrim).coerceIn(0, trimmed.length)
                    if (e > s) InlineLanguageSpan(s, e, sp.lang, sp.dir) else null
                }
                val adjustedLinks = inlineLinks.mapNotNull { lk ->
                    val s = (lk.start - leadTrim).coerceIn(0, trimmed.length)
                    val e = (lk.end - leadTrim).coerceIn(0, trimmed.length)
                    if (e > s) InlineLink(s, e, lk.href, lk.isNoteRef, lk.isBacklink) else null
                }
                val adjustedAnchors = inlineAnchorSpans.mapNotNull { (aid, rawS, rawE) ->
                    val s = (rawS - leadTrim).coerceIn(0, trimmed.length)
                    val e = (rawE - leadTrim).coerceIn(0, trimmed.length)
                    if (e > s) Triple(aid, s, e) else null
                }
                val adjustedRubySpans = inlineRubySpans.mapNotNull { rb ->
                    val s = (rb.start - leadTrim).coerceIn(0, trimmed.length)
                    val e = (rb.end - leadTrim).coerceIn(0, trimmed.length)
                    if (e > s) InlineRubySpan(s, e, rb.rubyText) else null
                }
                val activeRow = tableRowStack.lastOrNull()
                if (activeRow != null) {
                    if (activeRow.inCell) {
                        activeRow.cellParts.add(trimmed)
                    } else {
                        activeRow.cells.add(
                            TableCellMetadata(
                                text = trimmed,
                                isHeader = false,
                                rowIndex = activeRow.rowIndex,
                                colIndex = activeRow.nextColCursor++,
                            ),
                        )
                    }
                } else {
                    val bType = forceType ?: currentBlockType()
                    var prefix = ""
                    var depth = 0
                    if (bType == BlockType.LIST_ITEM) {
                        val activeLi = liStack.lastOrNull()
                        depth = activeLi?.depth ?: 0
                        val marker = activeLi?.pendingMarker
                        if (marker != null) {
                            prefix = marker
                            activeLi.pendingMarker = null
                        } else if (activeLi == null) {
                            prefix = "• "
                        }
                    }
                    val shift = prefix.length
                    val finalText = if (shift > 0) "$prefix$trimmed" else trimmed
                    val finalSpans = if (shift > 0) {
                        adjustedSpans.map { it.copy(start = it.start + shift, end = it.end + shift) }
                    } else adjustedSpans
                    val finalLangSpans = if (shift > 0) {
                        adjustedLangSpans.map { it.copy(start = it.start + shift, end = it.end + shift) }
                    } else adjustedLangSpans
                    val finalLinks = if (shift > 0) {
                        adjustedLinks.map { it.copy(start = it.start + shift, end = it.end + shift) }
                    } else adjustedLinks
                    val finalAnchors = if (shift > 0) {
                        adjustedAnchors.map { (aid, s, e) -> Triple(aid, s + shift, e + shift) }
                    } else adjustedAnchors
                    val finalRubySpans = if (shift > 0) {
                        adjustedRubySpans.map { it.copy(start = it.start + shift, end = it.end + shift) }
                    } else adjustedRubySpans
                    emitBlock(
                        type = bType,
                        text = finalText,
                        spans = finalSpans,
                        langSpans = finalLangSpans,
                        links = finalLinks,
                        listDepth = depth,
                        blockAnchorRanges = finalAnchors,
                        rubySpans = finalRubySpans,
                    )
                }
            }
            inlineBuf.setLength(0)
            inlineSpans.clear()
            inlineLangSpans.clear()
            inlineLinks.clear()
            inlineAnchorSpans.clear()
            inlineRubySpans.clear()
            rubyBaseStart = 0
            for (k in reopenedStyles.lastIndex downTo 0) {
                spanStack.addLast(reopenedStyles[k] to 0)
            }
            for (k in reopenedLangs.lastIndex downTo 0) {
                inlineLangStack.addLast(reopenedLangs[k].copy(start = 0))
            }
            for (k in reopenedLinks.lastIndex downTo 0) {
                linkStack.addLast(reopenedLinks[k].copy(start = 0))
            }
            for (k in reopenedAnchors.lastIndex downTo 0) {
                inlineAnchorStack.addLast(reopenedAnchors[k].copy(start = 0))
            }
        }

        fun finishCurrentCell(row: TableRowState) {
            if (!row.inCell) return
            flushInlineText()
            val cellText = row.cellParts.joinToString("\n")
            if (!row.currentCellEmittedInFragment || cellText.isNotEmpty()) {
                row.cells.add(
                    TableCellMetadata(
                        text = cellText,
                        isHeader = row.currentCellIsHeader,
                        rowIndex = row.rowIndex,
                        colIndex = row.currentCellColIndex,
                        rowSpan = row.currentCellRowSpan,
                        colSpan = row.currentCellColSpan,
                        scope = row.currentCellScope,
                        hasImage = row.currentCellHasImage && !row.currentCellEmittedInFragment,
                        imageEntryPath = if (row.currentCellEmittedInFragment) null else row.currentCellImagePath,
                        imageAlt = if (row.currentCellEmittedInFragment) null else row.currentCellImageAlt,
                        isDecorativeImage = if (row.currentCellEmittedInFragment) false else row.currentCellImageDecorative,
                    ),
                )
            }
            row.cellParts.clear()
            row.inCell = false
            row.currentCellHasImage = false
            row.currentCellImagePath = null
            row.currentCellImageAlt = null
            row.currentCellImageDecorative = false
            row.currentCellEmittedInFragment = false
        }

        fun emitTableRowCells(row: TableRowState, cellsToEmit: List<TableCellMetadata>) {
            if (cellsToEmit.none { it.text.isNotEmpty() || it.hasImage }) return
            val textParts = cellsToEmit.mapNotNull { cell ->
                when {
                    cell.text.isNotEmpty() -> cell.text
                    cell.hasImage && !cell.isDecorativeImage && !cell.imageAlt.isNullOrBlank() -> null
                    !cell.hasImage -> ""
                    else -> null
                }
            }
            val rowText = if (textParts.any { it.isNotBlank() }) {
                textParts.joinToString("  |  ")
            } else {
                cellsToEmit.mapNotNull { it.imageAlt?.takeIf { alt -> alt.isNotBlank() && !it.isDecorativeImage } }
                    .joinToString("  |  ")
            }
            if (rowText.isBlank() && cellsToEmit.none { it.hasImage }) return
            val grid = tableGridStack.lastOrNull()
            val colCount = maxOf(
                grid?.maxCols ?: 0,
                cellsToEmit.maxOfOrNull { it.colIndex + it.colSpan } ?: cellsToEmit.size,
            )
            if (grid != null && colCount > grid.maxCols) {
                grid.maxCols = colCount
            }
            val blockIdx = emitBlock(
                type = BlockType.TABLE_ROW,
                text = rowText,
                isTableHeader = row.hasHeaderCell && !row.hasDataCell,
                tableCells = cellsToEmit.toList(),
                tableRowIndex = row.rowIndex,
                tableColumnCount = colCount,
            )
            grid?.emittedRowBlockIndices?.add(blockIdx)
        }

        fun emitPendingTableRowFragment(row: TableRowState) {
            flushInlineText()
            if (row.inCell && (row.cellParts.isNotEmpty() || row.currentCellHasImage)) {
                row.cells.add(
                    TableCellMetadata(
                        text = row.cellParts.joinToString("\n"),
                        isHeader = row.currentCellIsHeader,
                        rowIndex = row.rowIndex,
                        colIndex = row.currentCellColIndex,
                        rowSpan = row.currentCellRowSpan,
                        colSpan = row.currentCellColSpan,
                        scope = row.currentCellScope,
                        hasImage = row.currentCellHasImage,
                        imageEntryPath = row.currentCellImagePath,
                        imageAlt = row.currentCellImageAlt,
                        isDecorativeImage = row.currentCellImageDecorative,
                    ),
                )
                row.cellParts.clear()
                row.currentCellEmittedInFragment = true
            }
            if (row.cells.isNotEmpty()) {
                emitTableRowCells(row, row.cells)
                row.cells.clear()
            }
        }

        fun flushTableRow() {
            val row = tableRowStack.lastOrNull() ?: return
            finishCurrentCell(row)
            if (row.cells.isNotEmpty()) {
                emitTableRowCells(row, row.cells)
            }
            tableRowStack.removeLast()
        }

        fun appendPlainText(decoded: String) {
            if (decoded.isEmpty()) return
            if (inRubyRp) return
            if (inRubyRt) {
                rubyRtBuf.append(decoded)
                return
            }
            val typo = currentTypography()
            if (typo.preservesSpaces) {
                for (ch in decoded) {
                    when (ch) {
                        '\r' -> {}
                        '\t' -> inlineBuf.append("    ")
                        else -> inlineBuf.append(ch)
                    }
                }
                return
            }
            if (typo.preservesLineBreaks) {
                for (ch in decoded) {
                    when {
                        ch == '\r' -> {}
                        ch == '\n' -> inlineBuf.append('\n')
                        ch.isWhitespace() -> {
                            if (inlineBuf.isNotEmpty() && !inlineBuf[inlineBuf.length - 1].isWhitespace()) {
                                inlineBuf.append(' ')
                            }
                        }
                        else -> inlineBuf.append(ch)
                    }
                }
                return
            }
            for (ch in decoded) {
                if (ch.isWhitespace()) {
                    if (inlineBuf.isNotEmpty() && !inlineBuf[inlineBuf.length - 1].isWhitespace()) {
                        inlineBuf.append(' ')
                    }
                } else {
                    inlineBuf.append(ch)
                }
            }
        }

        fun appendDecodedText(segment: String) {
            if (segment.isEmpty()) return
            appendPlainText(decodeEntities(segment))
        }

        fun mapBlockTag(tag: String, attrs: String): BlockType? = when (tag) {
            "h1" -> BlockType.HEADING_1
            "h2" -> BlockType.HEADING_2
            "h3", "h4", "h5", "h6" -> BlockType.HEADING_3
            "blockquote" -> BlockType.BLOCKQUOTE
            "li" -> BlockType.LIST_ITEM
            "figcaption", "caption" -> BlockType.CAPTION
            "aside" -> when {
                isFootnoteContainerAttrs(attrs) -> BlockType.FOOTNOTE
                isCalloutOrSidebarAttrs(attrs) -> BlockType.BLOCKQUOTE
                else -> BlockType.FOOTNOTE
            }
            "div", "section", "article" -> when {
                isFootnoteContainerAttrs(attrs) -> BlockType.FOOTNOTE
                isCalloutOrSidebarAttrs(attrs) -> BlockType.BLOCKQUOTE
                else -> BlockType.PARAGRAPH
            }
            "p", "header", "footer", "main", "nav", "pre",
            "figure", "ul", "ol", "table", "tbody", "thead", "tfoot", "dl", "dt", "dd" ->
                if (isFootnoteContainerAttrs(attrs)) BlockType.FOOTNOTE else BlockType.PARAGRAPH
            else -> null
        }

        fun mapInlineStyle(tag: String): SpanStyle? = when (tag) {
            "b", "strong" -> SpanStyle.BOLD
            "i", "em", "cite" -> SpanStyle.ITALIC
            "u", "ins" -> SpanStyle.UNDERLINE
            "s", "strike", "del" -> SpanStyle.STRIKE
            "code", "kbd", "tt" -> SpanStyle.CODE
            "sup" -> SpanStyle.SUP
            "sub" -> SpanStyle.SUB
            else -> null
        }

        val suppressedStack = ArrayList<String>(4)
        var i = 0
        val len = body.length
        while (i < len) {
            val lt = body.indexOf('<', i)
            if (lt < 0) {
                if (skipUntilCloseTag == null && suppressedStack.isEmpty() && svgTitleBuf == null && svgDescBuf == null) {
                    appendDecodedText(body.substring(i))
                }
                break
            }
            if (lt > i && skipUntilCloseTag == null && suppressedStack.isEmpty()) {
                val seg = body.substring(i, lt)
                when {
                    svgTitleBuf != null -> svgTitleBuf.append(decodeEntities(seg))
                    svgDescBuf != null -> svgDescBuf.append(decodeEntities(seg))
                    else -> appendDecodedText(seg)
                }
            }

            if (body.startsWith("<!--", lt)) {
                val endComment = body.indexOf("-->", lt + 4)
                i = if (endComment >= 0) endComment + 3 else len
                continue
            }
            if (body.startsWith("<![CDATA[", lt)) {
                val endCdata = body.indexOf("]]>", lt + 9)
                if (endCdata >= 0) {
                    if (skipUntilCloseTag == null && suppressedStack.isEmpty()) {
                        val rawCdata = body.substring(lt + 9, endCdata)
                        when {
                            svgTitleBuf != null -> svgTitleBuf.append(rawCdata)
                            svgDescBuf != null -> svgDescBuf.append(rawCdata)
                            else -> appendPlainText(rawCdata)
                        }
                    }
                    i = endCdata + 3
                } else {
                    i = len
                }
                continue
            }
            if (lt + 1 < len && (body[lt + 1] == '?' || body[lt + 1] == '!')) {
                val gt = body.indexOf('>', lt + 2)
                i = if (gt >= 0) gt + 1 else len
                continue
            }

            val nextCh = if (lt + 1 < len) body[lt + 1] else ' '
            val looksLikeTag = nextCh == '/' || nextCh in 'a'..'z' || nextCh in 'A'..'Z'
            if (!looksLikeTag) {
                if (skipUntilCloseTag == null && suppressedStack.isEmpty()) inlineBuf.append('<')
                i = lt + 1
                continue
            }

            var gt = lt + 1
            var quote = '\u0000'
            while (gt < len) {
                val c = body[gt]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else if (c == '"' || c == '\'') {
                    quote = c
                } else if (c == '>') {
                    break
                }
                gt++
            }
            if (gt >= len) {
                if (skipUntilCloseTag == null && suppressedStack.isEmpty()) appendDecodedText(body.substring(lt))
                break
            }

            val rawTag = body.substring(lt + 1, gt).trim()
            i = gt + 1
            if (rawTag.isEmpty()) continue

            val isClose = rawTag.startsWith("/")
            val selfClose = !isClose && rawTag.endsWith("/")
            val clean = rawTag.removePrefix("/").removeSuffix("/").trim()
            val spIdx = clean.indexOfFirst { it.isWhitespace() }
            val tagName = (if (spIdx >= 0) clean.substring(0, spIdx) else clean).substringAfter(':').lowercase()
            val attrs = if (spIdx >= 0) clean.substring(spIdx + 1) else ""

            if (skipUntilCloseTag != null) {
                if (isClose && tagName == skipUntilCloseTag) {
                    skipUntilCloseTag = null
                }
                continue
            }
            if (suppressedStack.isNotEmpty()) {
                if (isClose) {
                    val matchIdx = suppressedStack.lastIndexOf(tagName)
                    if (matchIdx >= 0) {
                        while (suppressedStack.size > matchIdx) {
                            suppressedStack.removeAt(suppressedStack.lastIndex)
                        }
                    }
                } else if (!selfClose && tagName !in VOID_HTML_TAGS) {
                    suppressedStack.add(tagName)
                }
                continue
            }
            if (!isClose && isSuppressedElement(tagName, attrs)) {
                if (!selfClose && tagName !in VOID_HTML_TAGS) {
                    suppressedStack.add(tagName)
                }
                continue
            }
            if (!isClose && !selfClose && (tagName == "script" || tagName == "style" || tagName == "head" || tagName == "map")) {
                skipUntilCloseTag = tagName
                continue
            }
            if (tagName == "area" || tagName == "map") {
                continue
            }
            if (tagName == "svg") {
                if (!isClose && !selfClose) {
                    if (svgDepth == 0) {
                        svgAriaLabel = fastAttr(attrs, "aria-label")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() }
                        svgTitleText = ""
                        svgDescText = ""
                        val r = fastAttr(attrs, "role")?.trim()?.lowercase()
                        val ah = fastAttr(attrs, "aria-hidden")?.trim()?.equals("true", ignoreCase = true) == true
                        svgDecorative = ah || r == "presentation" || r == "none"
                    }
                    svgDepth++
                } else if (isClose && svgDepth > 0) {
                    svgDepth--
                    if (svgDepth == 0) {
                        svgAriaLabel = null
                        svgTitleBuf = null
                        svgDescBuf = null
                        svgTitleText = ""
                        svgDescText = ""
                        svgDecorative = false
                    }
                }
                continue
            }
            if (svgDepth > 0 && (tagName == "title" || tagName == "desc")) {
                if (!isClose && !selfClose) {
                    if (tagName == "title") svgTitleBuf = StringBuilder() else svgDescBuf = StringBuilder()
                } else if (isClose) {
                    if (tagName == "title") {
                        svgTitleText = svgTitleBuf?.toString()?.trim().orEmpty()
                        svgTitleBuf = null
                    } else {
                        svgDescText = svgDescBuf?.toString()?.trim().orEmpty()
                        svgDescBuf = null
                    }
                }
                continue
            }

            val elementAnchors = ArrayList<String>(2)
            if (!isClose && attrs.isNotEmpty()) {
                fastAttr(attrs, "id")?.let { decodeEntities(it).trim() }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { elementAnchors.add(it) }
                if (tagName == "a") {
                    fastAttr(attrs, "name")?.let { decodeEntities(it).trim() }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { elementAnchors.add(it) }
                }
            }

            val tagLang = if (!isClose && attrs.isNotEmpty()) extractLangAttr(attrs) else null
            val tagDir = if (!isClose && attrs.isNotEmpty()) extractDirAttr(attrs) else null

            when (tagName) {
                "ruby" -> {
                    if (!isClose && !selfClose) {
                        inRuby = true
                        rubyBaseStart = inlineBuf.length
                    } else if (isClose) {
                        inRuby = false
                        inRubyRt = false
                        inRubyRp = false
                        rubyRtBuf.setLength(0)
                    }
                    continue
                }
                "rb" -> {
                    if (!isClose && !selfClose && inRuby) {
                        rubyBaseStart = inlineBuf.length
                    }
                    continue
                }
                "rp" -> {
                    if (inRuby) {
                        inRubyRp = !isClose && !selfClose
                    }
                    continue
                }
                "rt" -> {
                    if (inRuby) {
                        if (!isClose && !selfClose) {
                            inRubyRt = true
                            rubyRtBuf.setLength(0)
                        } else if (isClose) {
                            inRubyRt = false
                            val rtText = rubyRtBuf.toString().trim()
                            rubyRtBuf.setLength(0)
                            if (rtText.isNotEmpty() && inlineBuf.length > rubyBaseStart) {
                                inlineRubySpans.add(InlineRubySpan(rubyBaseStart, inlineBuf.length, rtText))
                            }
                            rubyBaseStart = inlineBuf.length
                        }
                    }
                    continue
                }
                "br" -> {
                    if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                    if (inlineBuf.isNotEmpty() && inlineBuf[inlineBuf.length - 1] != '\n') {
                        inlineBuf.append('\n')
                    }
                    continue
                }
                "hr" -> {
                    if (tableRowStack.isNotEmpty()) emitPendingTableRowFragment(tableRowStack.last()) else flushInlineText()
                    if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                    emitBlock(BlockType.HR, "")
                    continue
                }
                "img", "image" -> {
                    if (!isClose) {
                        val activeRow = tableRowStack.lastOrNull()
                        val svgFallbackDesc = if (svgDepth > 0) {
                            listOfNotNull(
                                svgAriaLabel,
                                svgTitleText.takeIf { it.isNotEmpty() },
                                svgDescText.takeIf { it.isNotEmpty() },
                            ).distinctBy { it.lowercase() }.joinToString(". ")
                        } else ""
                        val extractedImg = extractImageBlock(
                            attrs = attrs,
                            chapterDir = chapterDir,
                            blockIdx = blocks.size,
                            svgFallbackDesc = svgFallbackDesc,
                            svgDecorative = svgDepth > 0 && svgDecorative,
                            imageMaps = imageMaps,
                        )
                        if (activeRow != null) {
                            if (activeRow.inCell) {
                                activeRow.currentCellHasImage = true
                                if (extractedImg != null && activeRow.currentCellImagePath == null) {
                                    activeRow.currentCellImagePath = extractedImg.imageEntryPath
                                    activeRow.currentCellImageAlt = extractedImg.text
                                    activeRow.currentCellImageDecorative = extractedImg.isDecorativeImage
                                }
                            }
                            emitPendingTableRowFragment(activeRow)
                        } else {
                            flushInlineText()
                        }
                        if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                        extractedImg?.let { imgBlk ->
                            emitBlock(
                                BlockType.IMAGE,
                                imgBlk.text,
                                emptyList(),
                                imgBlk.imageEntryPath,
                                isDecorativeImage = imgBlk.isDecorativeImage,
                                imageMapAreas = imgBlk.imageMapAreas,
                            )
                        }
                    }
                    continue
                }
                "tr" -> {
                    if (!isClose) {
                        if (tableRowStack.isNotEmpty()) {
                            emitPendingTableRowFragment(tableRowStack.last())
                        } else {
                            flushInlineText()
                        }
                        if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                        val grid = tableGridStack.lastOrNull() ?: TableGridState().also { tableGridStack.addLast(it) }
                        grid.rowIndex++
                        // Decrement remaining rowspans from previous rows
                        val spanIter = grid.activeRowSpans.entries.iterator()
                        while (spanIter.hasNext()) {
                            val entry = spanIter.next()
                            if (entry.value <= 1) spanIter.remove() else entry.setValue(entry.value - 1)
                        }
                        if (!selfClose && (tagLang != null || tagDir != null)) {
                            contextStack.add(
                                ContextFrame(
                                    tag = tagName,
                                    lang = tagLang ?: currentLang(),
                                    dir = tagDir ?: currentDir(),
                                    cssHint = EpubCssStylesheet.ElementCssHint(tagName, elementAnchors.firstOrNull(), parseClassSet(attrs)),
                                    typography = currentTypography(),
                                ),
                            )
                        }
                        tableRowStack.addLast(TableRowState(rowIndex = grid.rowIndex))
                    } else {
                        flushTableRow()
                        val ctxIdx = contextStack.indexOfLast { it.tag == tagName }
                        if (ctxIdx > 1) {
                            while (contextStack.size > ctxIdx) contextStack.removeAt(contextStack.lastIndex)
                        }
                    }
                    continue
                }
                "td", "th" -> {
                    val row = tableRowStack.lastOrNull()
                    if (!isClose) {
                        if (row != null) {
                            if (row.inCell) finishCurrentCell(row) else flushInlineText()
                            if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                            val grid = tableGridStack.lastOrNull()
                            while (grid != null && grid.activeRowSpans.containsKey(row.nextColCursor)) {
                                row.nextColCursor++
                            }
                            val colSpan = fastAttr(attrs, "colspan")?.trim()?.toIntOrNull()?.coerceIn(1, 32) ?: 1
                            val rowSpan = fastAttr(attrs, "rowspan")?.trim()?.toIntOrNull()?.coerceIn(1, 32) ?: 1
                            val scope = fastAttr(attrs, "scope")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                            val isHeader = tagName == "th"
                            if (isHeader) row.hasHeaderCell = true else row.hasDataCell = true
                            row.currentCellIsHeader = isHeader
                            row.currentCellColIndex = row.nextColCursor
                            row.currentCellRowSpan = rowSpan
                            row.currentCellColSpan = colSpan
                            row.currentCellScope = scope
                            row.currentCellHasImage = false
                            if (grid != null && rowSpan > 1) {
                                for (c in row.nextColCursor until (row.nextColCursor + colSpan)) {
                                    grid.activeRowSpans[c] = rowSpan
                                }
                            }
                            row.nextColCursor += colSpan
                            if (grid != null && row.nextColCursor > grid.maxCols) {
                                grid.maxCols = row.nextColCursor
                            }
                            row.inCell = true
                        } else {
                            flushInlineText()
                            if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                        }
                    } else {
                        if (row != null) {
                            finishCurrentCell(row)
                        } else {
                            flushInlineText()
                        }
                    }
                    continue
                }
            }

            val blockType = mapBlockTag(tagName, attrs)
            if (blockType != null) {
                if (!isClose) {
                    if (tagName == "table" && tableRowStack.isNotEmpty()) {
                        emitPendingTableRowFragment(tableRowStack.last())
                    } else {
                        flushInlineText()
                    }
                    if (elementAnchors.isNotEmpty()) pendingAnchors.addAll(elementAnchors)
                    if (!selfClose) {
                        blockStack.add(tagName to blockType)
                        val elemHint = EpubCssStylesheet.ElementCssHint(
                            tag = tagName,
                            id = elementAnchors.firstOrNull(),
                            classes = parseClassSet(attrs),
                        )
                        val inlineStyleAttr = fastAttr(attrs, "style")
                        if (EpubCssStylesheet.scanInlineUnsupported(inlineStyleAttr, inlineUnsupportedProps)) {
                            chapterHasVerticalWritingMode = true
                        }
                        val resolvedCss = stylesheet.resolveForElement(
                            element = elemHint,
                            ancestors = currentCssAncestors(),
                            inlineStyleAttr = inlineStyleAttr,
                            inherited = currentTypography(),
                        )
                        contextStack.add(
                            ContextFrame(
                                tag = tagName,
                                lang = tagLang ?: currentLang(),
                                dir = tagDir ?: resolvedCss.dir ?: currentDir(),
                                cssHint = elemHint,
                                typography = resolvedCss.typography,
                            ),
                        )
                        when (tagName) {
                            "table" -> {
                                tableGridStack.addLast(TableGridState())
                            }
                            "ol" -> {
                                val startNum = fastAttr(attrs, "start")?.trim()?.toIntOrNull() ?: 1
                                val reversed = hasBooleanAttr(attrs, "reversed")
                                listStack.add(ListState("ol", ordered = true, nextNumber = startNum, step = if (reversed) -1 else 1))
                            }
                            "ul" -> {
                                listStack.add(ListState("ul", ordered = false, nextNumber = 0, step = 0))
                            }
                            "li" -> {
                                val depth = (listStack.size - 1).coerceAtLeast(0)
                                val parentList = listStack.lastOrNull()
                                val marker = if (parentList != null && parentList.ordered) {
                                    val explicitVal = fastAttr(attrs, "value")?.trim()?.toIntOrNull()
                                    if (explicitVal != null) parentList.nextNumber = explicitVal
                                    val num = parentList.nextNumber
                                    parentList.nextNumber += parentList.step
                                    "$num. "
                                } else {
                                    "• "
                                }
                                liStack.add(LiState(depth = depth, pendingMarker = marker))
                            }
                        }
                    }
                } else {
                    flushInlineText()
                    if (tagName == "table") {
                        if (tableRowStack.isNotEmpty()) {
                            flushTableRow()
                        }
                        if (tableGridStack.isNotEmpty()) {
                            val finishedGrid = tableGridStack.removeLast()
                            val totalRows = (finishedGrid.rowIndex + 1).coerceAtLeast(0)
                            val totalCols = finishedGrid.maxCols
                            for (bIdx in finishedGrid.emittedRowBlockIndices) {
                                val existing = blocks[bIdx]
                                blocks[bIdx] = existing.copy(
                                    tableRowCount = totalRows,
                                    tableColumnCount = maxOf(existing.tableColumnCount, totalCols),
                                )
                            }
                        }
                    }
                    when (tagName) {
                        "li" -> if (liStack.isNotEmpty()) liStack.removeAt(liStack.lastIndex)
                        "ol", "ul" -> {
                            val listIdx = listStack.indexOfLast { it.tag == tagName }
                            if (listIdx >= 0) {
                                while (listStack.size > listIdx) listStack.removeAt(listStack.lastIndex)
                            }
                        }
                    }
                    val matchIdx = blockStack.indexOfLast { it.first == tagName }
                    if (matchIdx >= 0) {
                        while (blockStack.size > matchIdx) {
                            blockStack.removeAt(blockStack.lastIndex)
                        }
                    }
                    val ctxIdx = contextStack.indexOfLast { it.tag == tagName }
                    if (ctxIdx > 1) {
                        while (contextStack.size > ctxIdx) {
                            contextStack.removeAt(contextStack.lastIndex)
                        }
                    }
                }
                continue
            }

            if (elementAnchors.isNotEmpty()) {
                pendingAnchors.addAll(elementAnchors)
                if (!isClose && !selfClose) {
                    for (aid in elementAnchors) {
                        inlineAnchorStack.addLast(OpenAnchorSpan(tagName, aid, inlineBuf.length))
                    }
                }
            } else if (isClose && inlineAnchorStack.isNotEmpty()) {
                val aIdx = inlineAnchorStack.indexOfLast { it.tag == tagName }
                if (aIdx >= 0) {
                    val open = inlineAnchorStack.removeAt(aIdx)
                    if (inlineBuf.length > open.start) {
                        inlineAnchorSpans.add(Triple(open.anchorId, open.start, inlineBuf.length))
                    }
                }
            }

            if (tagName == "a" && !selfClose) {
                if (!isClose) {
                    val href = fastAttr(attrs, "href")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() }
                    if (href != null) {
                        val epubType = fastAttr(attrs, "epub:type").orEmpty()
                        val role = fastAttr(attrs, "role").orEmpty()
                        val isNoteRef = hasToken(epubType, "noteref") || role.equals("doc-noteref", ignoreCase = true)
                        val isBacklink = hasToken(epubType, "backlink") ||
                            role.equals("doc-backlink", ignoreCase = true)
                        linkStack.addLast(OpenLink(href, isNoteRef, isBacklink, inlineBuf.length))
                    }
                } else {
                    if (linkStack.isNotEmpty()) {
                        val open = linkStack.removeLast()
                        if (inlineBuf.length > open.start) {
                            inlineLinks.add(InlineLink(open.start, inlineBuf.length, open.href, open.isNoteRef, open.isBacklink))
                        }
                    }
                }
            }

            if (!selfClose) {
                if (!isClose && (tagLang != null || tagDir != null)) {
                    inlineLangStack.addLast(OpenLangSpan(tagName, tagLang, tagDir, inlineBuf.length))
                } else if (isClose) {
                    val lIdx = inlineLangStack.indexOfLast { it.tag == tagName }
                    if (lIdx >= 0) {
                        val open = inlineLangStack.removeAt(lIdx)
                        if (inlineBuf.length > open.start) {
                            inlineLangSpans.add(InlineLanguageSpan(open.start, inlineBuf.length, open.lang, open.dir))
                        }
                    }
                }
            }

            val inlineStyle = mapInlineStyle(tagName)
            if (inlineStyle != null && !selfClose) {
                if (!isClose) {
                    spanStack.addLast(inlineStyle to inlineBuf.length)
                } else {
                    val idx = spanStack.indexOfLast { it.first == inlineStyle }
                    if (idx >= 0) {
                        val (style, start) = spanStack.removeAt(idx)
                        if (inlineBuf.length > start) {
                            inlineSpans.add(InlineSpan(start, inlineBuf.length, style))
                        }
                    }
                }
            }
        }

        while (tableRowStack.isNotEmpty()) flushTableRow()
        flushInlineText()

        if (pendingAnchors.isNotEmpty() && blocks.isNotEmpty()) {
            bindAnchorsTo(blocks.lastIndex, blocks.last().text.length)
        }
        // Promote EPUB 2 same-chapter footnote links (e.g. `<sup><a href="#fn1">1</a></sup>` pointing to
        // a BlockType.FOOTNOTE container) to `isNoteRef = true` without altering UTF-16 offsets (#181).
        for (bi in blocks.indices) {
            val blk = blocks[bi]
            if (blk.type == BlockType.FOOTNOTE || blk.links.isEmpty()) continue
            var changed = false
            val updatedLinks = blk.links.map { lk ->
                if (!lk.isNoteRef && lk.href.startsWith("#")) {
                    val frag = splitRawHref(lk.href).second
                    val targetIdx = if (frag != null) {
                        anchorToBlock[frag]
                            ?: anchorToBlock.entries.firstOrNull { it.key.equals(frag, ignoreCase = true) }?.value
                    } else null
                    if (targetIdx != null && blocks.getOrNull(targetIdx)?.type == BlockType.FOOTNOTE) {
                        changed = true
                        lk.copy(isNoteRef = true)
                    } else {
                        lk
                    }
                } else {
                    lk
                }
            }
            if (changed) {
                blocks[bi] = blk.copy(links = updatedLinks)
            }
        }
        // Promote untagged EPUB 2 backlinks inside BlockType.FOOTNOTE ONLY when they point back to
        // a block containing a note reference (or use a backlink glyph like ↩/↑), leaving ordinary
        // cross-references inside notes (e.g. glossary links) navigable as normal links (R850, #181).
        val noteRefBlockIndices = HashSet<Int>()
        for (bi in blocks.indices) {
            if (blocks[bi].links.any { it.isNoteRef }) noteRefBlockIndices.add(bi)
        }
        for (bi in blocks.indices) {
            val blk = blocks[bi]
            if (blk.type != BlockType.FOOTNOTE || blk.links.isEmpty()) continue
            var changed = false
            val updatedLinks = blk.links.map { lk ->
                if (!lk.isBacklink && !lk.isNoteRef && lk.href.startsWith("#")) {
                    val frag = splitRawHref(lk.href).second
                    val targetIdx = if (frag != null) {
                        anchorToBlock[frag]
                            ?: anchorToBlock.entries.firstOrNull { it.key.equals(frag, ignoreCase = true) }?.value
                    } else null
                    val linkText = blk.text.substring(lk.start.coerceIn(0, blk.text.length), lk.end.coerceIn(0, blk.text.length)).trim()
                    val isBackGlyph = linkText == "↩" || linkText == "↑" || linkText == "⏎" || linkText == "⤴"
                    if ((targetIdx != null && targetIdx in noteRefBlockIndices) || isBackGlyph) {
                        changed = true
                        lk.copy(isBacklink = true)
                    } else {
                        lk
                    }
                } else {
                    lk
                }
            }
            if (changed) {
                blocks[bi] = blk.copy(links = updatedLinks)
            }
        }
        val finalWritingMode = when {
            docWritingMode != WritingModeHint.HORIZONTAL_TB -> docWritingMode
            blocks.any { it.typography.writingMode == WritingModeHint.VERTICAL_RL } -> WritingModeHint.VERTICAL_RL
            blocks.any { it.typography.writingMode == WritingModeHint.VERTICAL_LR } -> WritingModeHint.VERTICAL_LR
            else -> WritingModeHint.HORIZONTAL_TB
        }
        val finalDiagnostics = CssStyleDiagnostics(
            parsedRulesCount = stylesheet.diagnostics.parsedRulesCount,
            unsupportedProperties = inlineUnsupportedProps.toList(),
            hasVerticalWritingMode = chapterHasVerticalWritingMode || finalWritingMode != WritingModeHint.HORIZONTAL_TB,
            hasFontObfuscation = hasFontObfuscation,
        )
        return ParsedChapter(
            blocks = blocks,
            anchorToBlock = anchorToBlock,
            anchorRanges = anchorRanges,
            documentLang = docLang,
            documentDir = docDir,
            writingMode = finalWritingMode,
            cssDiagnostics = finalDiagnostics,
        )
    }

    private fun parseClassSet(attrs: String): Set<String> {
        val raw = fastAttr(attrs, "class")?.trim().orEmpty()
        if (raw.isEmpty()) return emptySet()
        return raw.split(Regex("\\s+")).mapNotNull { it.trim().lowercase().takeIf { c -> c.isNotEmpty() } }.toSet()
    }

    private fun isCalloutOrSidebarAttrs(attrs: String): Boolean {
        if (attrs.isEmpty()) return false
        val epubType = fastAttr(attrs, "epub:type").orEmpty()
        if (hasToken(epubType, "sidebar") ||
            hasToken(epubType, "tip") ||
            hasToken(epubType, "notice") ||
            hasToken(epubType, "warning") ||
            hasToken(epubType, "callout") ||
            hasToken(epubType, "admonition")
        ) {
            return true
        }
        val role = fastAttr(attrs, "role").orEmpty()
        if (role.equals("note", ignoreCase = true) ||
            role.equals("complementary", ignoreCase = true) ||
            role.equals("doc-tip", ignoreCase = true) ||
            role.equals("doc-notice", ignoreCase = true)
        ) {
            return true
        }
        val cls = fastAttr(attrs, "class").orEmpty()
        return cls.split(Regex("\\s+")).any { token ->
            token.equals("callout", ignoreCase = true) ||
                token.equals("sidebar", ignoreCase = true) ||
                token.equals("admonition", ignoreCase = true) ||
                token.equals("tip", ignoreCase = true) ||
                token.equals("warning", ignoreCase = true) ||
                token.equals("caution", ignoreCase = true) ||
                token.equals("important", ignoreCase = true) ||
                token.equals("info-box", ignoreCase = true) ||
                token.equals("note-box", ignoreCase = true) ||
                token.startsWith("callout-", ignoreCase = true) ||
                token.startsWith("admonition-", ignoreCase = true)
        }
    }

    private fun isFootnoteContainerAttrs(attrs: String): Boolean {
        if (attrs.isEmpty()) return false
        val epubType = fastAttr(attrs, "epub:type").orEmpty()
        if (hasToken(epubType, "footnote") || hasToken(epubType, "endnote") || hasToken(epubType, "rearnote")) {
            return true
        }
        val role = fastAttr(attrs, "role").orEmpty()
        if (role.equals("doc-footnote", ignoreCase = true) || role.equals("doc-endnote", ignoreCase = true)) {
            return true
        }
        val cls = fastAttr(attrs, "class").orEmpty()
        if (cls.split(Regex("\\s+")).any { token ->
                token.equals("footnote", ignoreCase = true) ||
                    token.equals("endnote", ignoreCase = true) ||
                    token.equals("rearnote", ignoreCase = true) ||
                    token.startsWith("footnote-", ignoreCase = true) ||
                    token.startsWith("endnote-", ignoreCase = true)
            }
        ) {
            return true
        }
        return attrs.contains("footnote", ignoreCase = true)
    }

    private val VOID_HTML_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr",
    )

    private fun extractOpeningTagAttrs(html: String, tagName: String): String {
        var skipRawTag: String? = null
        var found: String? = null
        forEachXmlTagEvent(html) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, _, _ ->
            if (found != null) return@forEachXmlTagEvent
            val rawName = html.substring(nameStart, nameEnd)
            val local = rawName.substringAfter(':').lowercase()
            if (skipRawTag != null) {
                if (isClosing && local == skipRawTag) skipRawTag = null
                return@forEachXmlTagEvent
            }
            if (!isClosing && !isSelfClosing && (local == "script" || local == "style")) {
                skipRawTag = local
                return@forEachXmlTagEvent
            }
            if (!isClosing && local.equals(tagName, ignoreCase = true)) {
                found = html.substring(nameEnd, attrsEnd)
            }
        }
        return found ?: ""
    }

    private fun extractBodyElement(rawHtml: String): Triple<String, Int, Int>? {
        var skipRawTag: String? = null
        var bodyAttrs: String? = null
        var contentStart = -1
        var contentEnd = -1
        var bodyDepth = 0
        forEachXmlTagEvent(rawHtml) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, tagStart, tagEnd ->
            if (contentEnd >= 0) return@forEachXmlTagEvent
            val rawName = rawHtml.substring(nameStart, nameEnd)
            val local = rawName.substringAfter(':').lowercase()
            if (skipRawTag != null) {
                if (isClosing && local == skipRawTag) skipRawTag = null
                return@forEachXmlTagEvent
            }
            if (!isClosing && !isSelfClosing && (local == "script" || local == "style")) {
                skipRawTag = local
                return@forEachXmlTagEvent
            }
            if (local == "body") {
                if (!isClosing) {
                    if (bodyAttrs == null) {
                        bodyAttrs = rawHtml.substring(nameEnd, attrsEnd)
                        contentStart = tagEnd
                        if (isSelfClosing) {
                            contentEnd = tagEnd
                        } else {
                            bodyDepth = 1
                        }
                    } else if (!isSelfClosing) {
                        bodyDepth++
                    }
                } else if (bodyDepth > 0) {
                    bodyDepth--
                    if (bodyDepth == 0) {
                        contentEnd = tagStart
                    }
                }
            }
        }
        val attrs = bodyAttrs ?: return null
        val end = if (contentEnd >= 0) contentEnd else rawHtml.length
        return Triple(attrs, contentStart, end)
    }

    private fun hasInlineDisplayNone(attrs: String): Boolean {
        val rawStyle = fastAttr(attrs, "style") ?: return false
        val style = decodeEntities(rawStyle)
        if (!style.contains("display", ignoreCase = true)) return false
        var displayNone = false
        val cleaned = RE_CSS_COMMENT.replace(style, "")
        for (decl in cleaned.split(';')) {
            val colon = decl.indexOf(':')
            if (colon <= 0) continue
            val prop = decl.substring(0, colon).trim()
            if (!prop.equals("display", ignoreCase = true)) continue
            var value = decl.substring(colon + 1).trim()
            val bangIdx = value.indexOf('!')
            if (bangIdx >= 0) value = value.substring(0, bangIdx).trim()
            displayNone = value.equals("none", ignoreCase = true)
        }
        return displayNone
    }

    private fun isSuppressedElement(tagName: String, attrs: String): Boolean =
        tagName == "template" || (attrs.isNotEmpty() && (hasBooleanAttr(attrs, "hidden") || hasInlineDisplayNone(attrs)))

    private fun extractLangAttr(attrs: String): String? {
        if (attrs.isBlank()) return null
        val raw = fastAttr(attrs, "xml:lang") ?: fastAttr(attrs, "lang") ?: return null
        return decodeEntities(raw).trim().takeIf { it.isNotEmpty() }
    }

    private fun extractDirAttr(attrs: String): TextDirectionHint? {
        if (attrs.isBlank()) return null
        return when (fastAttr(attrs, "dir")?.trim()?.lowercase()) {
            "ltr" -> TextDirectionHint.LTR
            "rtl" -> TextDirectionHint.RTL
            "auto" -> TextDirectionHint.AUTO
            else -> null
        }
    }

    private fun hasBooleanAttr(attrs: String, name: String): Boolean {
        if (attrs.isBlank()) return false
        var pos = 0
        val len = attrs.length
        while (pos < len) {
            while (pos < len && (attrs[pos].isWhitespace() || attrs[pos] == '/')) pos++
            if (pos >= len) break
            val nameStart = pos
            while (pos < len && !attrs[pos].isWhitespace() && attrs[pos] != '=' && attrs[pos] != '/') pos++
            val nameEnd = pos
            val matches = (nameEnd - nameStart == name.length) &&
                attrs.regionMatches(nameStart, name, 0, name.length, ignoreCase = true)
            while (pos < len && attrs[pos].isWhitespace()) pos++
            if (pos < len && attrs[pos] == '=') {
                pos++
                while (pos < len && attrs[pos].isWhitespace()) pos++
                if (pos < len && (attrs[pos] == '"' || attrs[pos] == '\'')) {
                    val q = attrs[pos++]
                    val endQ = attrs.indexOf(q, pos)
                    pos = if (endQ >= 0) endQ + 1 else len
                } else {
                    while (pos < len && !attrs[pos].isWhitespace()) pos++
                }
            }
            if (matches) return true
        }
        return false
    }

    /**
     * Parses inline HTML tags (`<b>`, `<strong>`, `<i>`, `<em>`, `<u>`, `<s>`, `<del>`,
     * `<code>`, `<sup>`, `<sub>`, `<br/>`) into clean plain text + exact [InlineSpan] ranges.
     */
    fun parseInlineRichText(fragment: String): Pair<String, List<InlineSpan>> {
        val sb = StringBuilder(fragment.length)
        val spans = mutableListOf<InlineSpan>()
        val openStack = ArrayDeque<Pair<SpanStyle, Int>>()

        var i = 0
        val len = fragment.length
        while (i < len) {
            val ch = fragment[i]
            if (ch == '<') {
                if (fragment.startsWith("<!--", i)) {
                    val endComment = fragment.indexOf("-->", i + 4)
                    i = if (endComment >= 0) endComment + 3 else len
                    continue
                }
                if (fragment.startsWith("<![CDATA[", i)) {
                    val endCdata = fragment.indexOf("]]>", i + 9)
                    if (endCdata >= 0) {
                        appendCollapsedWhitespace(sb, fragment.substring(i + 9, endCdata))
                        i = endCdata + 3
                    } else {
                        i = len
                    }
                    continue
                }
                val nextCh = if (i + 1 < len) fragment[i + 1] else ' '
                val looksLikeTag = nextCh == '/' || nextCh == '!' || nextCh == '?' || nextCh in 'a'..'z' || nextCh in 'A'..'Z'
                val closeIdx = if (looksLikeTag) fragment.indexOf('>', i + 1) else -1
                if (closeIdx < 0) {
                    appendCollapsedWhitespace(sb, "<")
                    i++
                    continue
                }
                val rawTag = fragment.substring(i + 1, closeIdx).trim()
                i = closeIdx + 1

                val isClosing = rawTag.startsWith("/")
                val tagName = rawTag.removePrefix("/").substringBefore(' ').substringBefore('/').lowercase()
                if (tagName == "br") {
                    if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
                    continue
                }
                val style = when (tagName) {
                    "b", "strong" -> SpanStyle.BOLD
                    "i", "em", "cite" -> SpanStyle.ITALIC
                    "u", "ins" -> SpanStyle.UNDERLINE
                    "s", "strike", "del" -> SpanStyle.STRIKE
                    "code", "tt" -> SpanStyle.CODE
                    "sup" -> SpanStyle.SUP
                    "sub" -> SpanStyle.SUB
                    else -> null
                } ?: continue

                if (!isClosing) {
                    if (!rawTag.endsWith("/")) openStack.addLast(style to sb.length)
                } else {
                    for (k in openStack.indices.reversed()) {
                        if (openStack[k].first == style) {
                            val (_, startPos) = openStack.removeAt(k)
                            if (sb.length > startPos) {
                                spans.add(InlineSpan(startPos, sb.length, style))
                            }
                            break
                        }
                    }
                }
            } else {
                val nextTag = fragment.indexOf('<', i).let { if (it < 0) len else it }
                val chunk = decodeEntities(fragment.substring(i, nextTag))
                appendCollapsedWhitespace(sb, chunk)
                i = nextTag
            }
        }

        // Trim leading/trailing spaces while adjusting span offsets accurately
        val rawStr = sb.toString()
        var trimStart = 0
        while (trimStart < rawStr.length && rawStr[trimStart].isWhitespace()) trimStart++
        var trimEnd = rawStr.length
        while (trimEnd > trimStart && rawStr[trimEnd - 1].isWhitespace()) trimEnd--

        val trimmed = rawStr.substring(trimStart, trimEnd)
        if (trimStart == 0 && trimEnd == rawStr.length) {
            return trimmed to spans
        }
        val adjusted = spans.mapNotNull { sp ->
            val s = (sp.start - trimStart).coerceIn(0, trimmed.length)
            val e = (sp.end - trimStart).coerceIn(0, trimmed.length)
            if (e > s) InlineSpan(s, e, sp.style) else null
        }
        return trimmed to adjusted
    }

    private fun appendCollapsedWhitespace(sb: StringBuilder, text: String) {
        var lastWasSpace = sb.isEmpty() || sb[sb.length - 1] == ' ' || sb[sb.length - 1] == '\n'
        for (c in text) {
            if (c == '\n') {
                sb.append('\n')
                lastWasSpace = true
            } else if (c.isWhitespace() || c == '\u00A0') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(c)
                lastWasSpace = false
            }
        }
    }

    private fun extractImageBlock(
        attrs: String,
        chapterDir: String,
        blockIdx: Int,
        svgFallbackDesc: String = "",
        svgDecorative: Boolean = false,
        imageMaps: Map<String, List<ImageMapArea>> = emptyMap(),
    ): ReaderBlock? {
        val rawSrc = fastAttr(attrs, "src") ?: fastAttr(attrs, "xlink:href") ?: fastAttr(attrs, "href")
        if (rawSrc.isNullOrBlank() || EpubSvgAndImageHelper.isRemoteOrUnsafeUri(rawSrc)) return null
        val localPath = splitRawHref(rawSrc).first
        if (localPath.isEmpty()) return null
        val resolved = resolvePath(chapterDir, localPath)
        val rawAlt = fastAttr(attrs, "alt")
        val explicitAlt = rawAlt?.let { decodeEntities(it).trim() }
        val ariaLabel = fastAttr(attrs, "aria-label")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() }
        val titleAttr = fastAttr(attrs, "title")?.let { decodeEntities(it).trim() }?.takeIf { it.isNotEmpty() }
        val alt = when {
            !explicitAlt.isNullOrEmpty() -> explicitAlt
            rawAlt != null -> "" // Explicit empty alt="" marks decorative image
            !ariaLabel.isNullOrEmpty() -> ariaLabel
            svgFallbackDesc.isNotEmpty() -> svgFallbackDesc
            !titleAttr.isNullOrEmpty() -> titleAttr
            else -> ""
        }
        val mapAreas = EpubSvgAndImageHelper.resolveImageMapAreas(fastAttr(attrs, "usemap"), imageMaps)
        val role = fastAttr(attrs, "role")?.trim()?.lowercase()
        val ariaHidden = fastAttr(attrs, "aria-hidden")?.trim()?.equals("true", ignoreCase = true) == true
        val isDecorative = mapAreas.isEmpty() && (
            svgDecorative || ariaHidden || role == "presentation" || role == "none" || (rawAlt != null && alt.isEmpty())
        )
        return ReaderBlock(
            index = blockIdx,
            type = BlockType.IMAGE,
            text = alt,
            imageEntryPath = resolved,
            isDecorativeImage = isDecorative,
            imageMapAreas = mapAreas,
        )
    }

    private fun parseEpub3NavFast(
        navHtml: String,
        navPath: String,
        spineIndexByHref: Map<String, Int>,
        spineIndexByHrefLower: Map<String, Int>,
    ): List<TocEntry> {
        val cleanNavHtml = stripXmlCommentsOutsideCdata(navHtml)
        val navMatch = RE_NAV_TOC_OPEN.find(cleanNavHtml) ?: return emptyList()
        val navStart = navMatch.range.first
        val navEnd = findCloseTagOutsideSpecial(cleanNavHtml, navMatch.range.last + 1, "</nav>")
            .let { if (it > navStart) it else cleanNavHtml.length }
        val section = cleanNavHtml.substring(navStart, navEnd)

        val result = ArrayList<TocEntry>(128)
        var depth = -1
        for (m in RE_NAV_OL_TOKEN.findAll(section)) {
            val v = m.value
            when {
                v.startsWith("<ol", ignoreCase = true) -> depth++
                v.startsWith("</ol", ignoreCase = true) -> depth = (depth - 1).coerceAtLeast(-1)
                else -> {
                    val (rawPath, fragment) = fastAttr(m.groupValues[1], "href")?.let { splitRawHref(it) } ?: continue
                    val label = parseInlineRichText(m.groupValues[2]).first
                    if (label.isEmpty() || (rawPath.isEmpty() && fragment == null)) continue
                    val resolved = if (rawPath.isEmpty()) navPath else resolvePath(parentDir(navPath), rawPath)
                    val spineIdx = spineIndexByHref[resolved] ?: spineIndexByHrefLower[resolved.lowercase()] ?: -1
                    val fullHref = if (fragment != null) "$resolved#$fragment" else resolved
                    result.add(TocEntry(label, fullHref, spineIdx, depth.coerceAtLeast(0), fragment = fragment))
                }
            }
        }
        return result
    }

    private val RE_NAV_PAGELIST_OPEN = Regex("""<nav\b[^>]*\bepub:type\s*=\s*["'][^"']*\bpage-list\b[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val RE_NAV_LANDMARKS_OPEN = Regex("""<nav\b[^>]*\bepub:type\s*=\s*["'][^"']*\blandmarks\b[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE)

    private fun parseEpub3PageListFast(
        navHtml: String,
        navPath: String,
        spineIndexByHref: Map<String, Int>,
        spineIndexByHrefLower: Map<String, Int>,
    ): List<PrintPageEntry> {
        val cleanNavHtml = stripXmlCommentsOutsideCdata(navHtml)
        val mOpen = RE_NAV_PAGELIST_OPEN.find(cleanNavHtml) ?: return emptyList()
        val end = findCloseTagOutsideSpecial(cleanNavHtml, mOpen.range.last + 1, "</nav>")
            .let { if (it > mOpen.range.first) it else cleanNavHtml.length }
        val section = cleanNavHtml.substring(mOpen.range.first, end)
        val out = ArrayList<PrintPageEntry>()
        for (m in RE_NAV_OL_TOKEN.findAll(section)) {
            if (m.value.startsWith("<ol", true) || m.value.startsWith("</ol", true)) continue
            val (rawPath, fragment) = fastAttr(m.groupValues[1], "href")?.let { splitRawHref(it) } ?: continue
            val label = parseInlineRichText(m.groupValues[2]).first.trim()
            if (label.isEmpty() || (rawPath.isEmpty() && fragment == null)) continue
            val resolved = if (rawPath.isEmpty()) navPath else resolvePath(parentDir(navPath), rawPath)
            val spineIdx = spineIndexByHref[resolved] ?: spineIndexByHrefLower[resolved.lowercase()] ?: -1
            val fullHref = if (fragment != null) "$resolved#$fragment" else resolved
            out.add(PrintPageEntry(label, fullHref, spineIdx, fragment))
        }
        return out
    }

    private fun parseEpub3LandmarksFast(
        navHtml: String,
        navPath: String,
        spineIndexByHref: Map<String, Int>,
        spineIndexByHrefLower: Map<String, Int>,
    ): List<LandmarkEntry> {
        val cleanNavHtml = stripXmlCommentsOutsideCdata(navHtml)
        val mOpen = RE_NAV_LANDMARKS_OPEN.find(cleanNavHtml) ?: return emptyList()
        val end = findCloseTagOutsideSpecial(cleanNavHtml, mOpen.range.last + 1, "</nav>")
            .let { if (it > mOpen.range.first) it else cleanNavHtml.length }
        val section = cleanNavHtml.substring(mOpen.range.first, end)
        val out = ArrayList<LandmarkEntry>()
        for (m in RE_NAV_OL_TOKEN.findAll(section)) {
            if (m.value.startsWith("<ol", true) || m.value.startsWith("</ol", true)) continue
            val attrs = m.groupValues[1]
            val (rawPath, fragment) = fastAttr(attrs, "href")?.let { splitRawHref(it) } ?: continue
            val title = parseInlineRichText(m.groupValues[2]).first.trim()
            val epubType = fastAttr(attrs, "epub:type")?.trim().orEmpty()
            if (title.isEmpty() || (rawPath.isEmpty() && fragment == null)) continue
            val resolved = if (rawPath.isEmpty()) navPath else resolvePath(parentDir(navPath), rawPath)
            val spineIdx = spineIndexByHref[resolved] ?: spineIndexByHrefLower[resolved.lowercase()] ?: -1
            val fullHref = if (fragment != null) "$resolved#$fragment" else resolved
            out.add(LandmarkEntry(epubType, title, fullHref, spineIdx, fragment))
        }
        return out
    }

    private fun parseNcxFast(
        ncxXml: String,
        ncxDir: String,
        spineIndexByHref: Map<String, Int>,
        spineIndexByHrefLower: Map<String, Int>,
    ): List<TocEntry> {
        val result = ArrayList<TocEntry>(256)
        var navMapDepth = 0
        var seenNavMap = false
        var navMapClosed = false
        var depth = 0
        var textStart = -1
        var pendingLabel: String? = null
        forEachXmlTagEvent(ncxXml) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, tagStart, tagEnd ->
            if (navMapClosed) return@forEachXmlTagEvent
            val local = ncxXml.substring(nameStart, nameEnd).substringAfter(':').lowercase()
            if (local == "navmap") {
                if (!isClosing && !isSelfClosing) {
                    seenNavMap = true
                    navMapDepth++
                } else if (isClosing && navMapDepth > 0) {
                    navMapDepth--
                    if (navMapDepth == 0) navMapClosed = true
                }
                return@forEachXmlTagEvent
            }
            if (seenNavMap && navMapDepth == 0) return@forEachXmlTagEvent
            when (local) {
                "navpoint" -> {
                    if (isClosing) {
                        depth = (depth - 1).coerceAtLeast(0)
                        pendingLabel = null
                        textStart = -1
                    } else if (!isSelfClosing) {
                        depth++
                        pendingLabel = null
                        textStart = -1
                    }
                }
                "text" -> {
                    if (depth > 0) {
                        if (!isClosing && !isSelfClosing) {
                            textStart = tagEnd
                        } else if (isClosing && textStart >= 0) {
                            pendingLabel = extractXmlTextContent(ncxXml.substring(textStart, tagStart))
                            textStart = -1
                        }
                    }
                }
                "content" -> {
                    if (!isClosing && depth > 0) {
                        val label = pendingLabel
                        val rawAttrs = ncxXml.substring(nameEnd, attrsEnd)
                        val rawSrc = fastAttr(rawAttrs, "src")
                        if (!label.isNullOrEmpty() && !rawSrc.isNullOrBlank()) {
                            val (rawPath, fragment) = splitRawHref(rawSrc)
                            val resolved = resolvePath(ncxDir, rawPath)
                            val spineIdx = spineIndexByHref[resolved] ?: spineIndexByHrefLower[resolved.lowercase()] ?: -1
                            val fullHref = if (fragment != null) "$resolved#$fragment" else resolved
                            result.add(TocEntry(label, fullHref, spineIdx, (depth - 1).coerceAtLeast(0), fragment = fragment))
                        }
                        pendingLabel = null
                    }
                }
            }
        }
        return result
    }

    private fun parseNcxPageListFast(
        ncxXml: String,
        ncxDir: String,
        spineIndexByHref: Map<String, Int>,
        spineIndexByHrefLower: Map<String, Int>,
    ): List<PrintPageEntry> {
        val out = ArrayList<PrintPageEntry>()
        var pageListDepth = 0
        var pageListClosed = false
        var inTarget = false
        var fallbackValue: String? = null
        var textStart = -1
        var pendingLabel: String? = null
        forEachXmlTagEvent(ncxXml) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, tagStart, tagEnd ->
            if (pageListClosed) return@forEachXmlTagEvent
            val local = ncxXml.substring(nameStart, nameEnd).substringAfter(':').lowercase()
            if (local == "pagelist") {
                if (!isClosing && !isSelfClosing) {
                    pageListDepth++
                } else if (isClosing && pageListDepth > 0) {
                    pageListDepth--
                    if (pageListDepth == 0) pageListClosed = true
                }
                return@forEachXmlTagEvent
            }
            if (pageListDepth == 0) return@forEachXmlTagEvent
            when (local) {
                "pagetarget" -> {
                    if (isClosing) {
                        inTarget = false
                        fallbackValue = null
                        pendingLabel = null
                        textStart = -1
                    } else if (!isSelfClosing) {
                        inTarget = true
                        val rawAttrs = ncxXml.substring(nameEnd, attrsEnd)
                        fallbackValue = fastAttr(rawAttrs, "value")
                            ?.let { decodeEntities(it).trim() }
                            ?.takeIf { it.isNotEmpty() }
                        pendingLabel = null
                        textStart = -1
                    }
                }
                "text" -> {
                    if (inTarget) {
                        if (!isClosing && !isSelfClosing) {
                            textStart = tagEnd
                        } else if (isClosing && textStart >= 0) {
                            pendingLabel = extractXmlTextContent(ncxXml.substring(textStart, tagStart))
                                .takeIf { it.isNotEmpty() }
                            textStart = -1
                        }
                    }
                }
                "content" -> {
                    if (!isClosing && inTarget) {
                        val label = pendingLabel ?: fallbackValue
                        val rawAttrs = ncxXml.substring(nameEnd, attrsEnd)
                        val rawSrc = fastAttr(rawAttrs, "src")
                        if (!label.isNullOrEmpty() && !rawSrc.isNullOrBlank()) {
                            val (rawPath, fragment) = splitRawHref(rawSrc)
                            val resolved = resolvePath(ncxDir, rawPath)
                            val spineIdx = spineIndexByHref[resolved] ?: spineIndexByHrefLower[resolved.lowercase()] ?: -1
                            val fullHref = if (fragment != null) "$resolved#$fragment" else resolved
                            out.add(PrintPageEntry(label, fullHref, spineIdx, fragment))
                        }
                        pendingLabel = null
                    }
                }
            }
        }
        return out
    }

    private data class ManifestEntry(
        val id: String,
        val href: String,
        val mediaType: String,
        val fallback: String? = null,
        val mediaOverlay: String? = null,
    )

    private val FONT_OBFUSCATION_ALGORITHMS = setOf(
        "http://www.idpf.org/2008/embedding",
        "http://ns.adobe.com/pdf/enc#rc",
    )

    private fun hasZipEntry(zip: ZipFile, path: String): Boolean =
        zip.getEntry(path) != null || zip.entries().asSequence().any { it.name.equals(path, ignoreCase = true) }

    /**
     * Parses `<rootfile>` entries from `META-INF/container.xml` using scoped XML namespaces
     * (ignoring XML comments, CDATA, PIs, and declarations), selecting the first existing OPF
     * package rendition (`application/oebps-package+xml`) while returning all declared rootfile
     * paths for multi-rendition diagnostics (#184, #670).
     */
    private fun resolveContainerRootfiles(zip: ZipFile, containerXml: String): Pair<String, List<String>>? {
        val scope = XmlNamespaceScope()
        val elementStack = ArrayDeque<String>(8)
        var allowNamespaceLess = true
        var containerDepth = 0
        var rootfilesDepth = 0
        val allPaths = ArrayList<String>(4)
        val opfTyped = ArrayList<String>(4)

        forEachXmlTagEvent(containerXml, 0, containerXml.length) { isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, _, _ ->
            val rawName = containerXml.substring(nameStart, nameEnd)
            if (isClosing) {
                val idx = elementStack.lastIndexOf(rawName)
                if (idx >= 0) {
                    while (elementStack.size > idx) {
                        val poppedDepth = elementStack.size
                        if (rootfilesDepth == poppedDepth) rootfilesDepth = 0
                        if (containerDepth == poppedDepth) containerDepth = 0
                        elementStack.removeLast()
                        scope.popElement()
                    }
                }
                return@forEachXmlTagEvent
            }

            val rawAttrs = if (attrsEnd > nameEnd) containerXml.substring(nameEnd, attrsEnd) else ""
            scope.pushElement(rawAttrs)
            elementStack.addLast(rawName)
            val currentDepth = elementStack.size
            val (uri, local, prefix) = scope.resolveElement(rawName)

            when {
                containerDepth == 0 -> {
                    val rootAllowNsLess = !scope.hasAnyDeclaration
                    if (!isSelfClosing && isOcfElement(uri, prefix, local, "container", rootAllowNsLess)) {
                        allowNamespaceLess = rootAllowNsLess
                        containerDepth = currentDepth
                    }
                }
                rootfilesDepth == 0 -> {
                    if (!isSelfClosing && isOcfElement(uri, prefix, local, "rootfiles", allowNamespaceLess)) {
                        rootfilesDepth = currentDepth
                    }
                }
                isOcfElement(uri, prefix, local, "rootfile", allowNamespaceLess) -> {
                    val rawPath = fastAttr(rawAttrs, "full-path")
                    if (rawPath != null) {
                        val normalized = resolvePath("", splitRawHref(rawPath).first)
                        if (normalized.isNotEmpty()) {
                            allPaths.add(normalized)
                            val mt = fastAttr(rawAttrs, "media-type")?.trim()
                            if (mt.isNullOrEmpty() || mt.equals("application/oebps-package+xml", ignoreCase = true)) {
                                opfTyped.add(normalized)
                            }
                        }
                    }
                }
            }

            if (isSelfClosing) {
                elementStack.removeLast()
                scope.popElement()
            }
        }
        if (allPaths.isEmpty()) return null
        val selected = opfTyped.firstOrNull { hasZipEntry(zip, it) }
            ?: opfTyped.firstOrNull()
            ?: allPaths.firstOrNull { hasZipEntry(zip, it) }
            ?: allPaths.first()
        return selected to allPaths
    }

    private class XmlNamespaceScope {
        private var defaultNs: String = ""
        private val bindings = HashMap<String, String>()
        private val undoStack = ArrayDeque<List<UndoEntry>>()
        var hasAnyDeclaration: Boolean = false
            private set

        private class UndoEntry(val isDefault: Boolean, val prefix: String, val previousUri: String?)

        fun pushElement(attrs: String) {
            var undo: ArrayList<UndoEntry>? = null
            if (attrs.contains("xmlns", ignoreCase = true)) {
                forEachAttr(attrs) { name, value ->
                    when {
                        name == "xmlns" -> {
                            hasAnyDeclaration = true
                            val list = undo ?: ArrayList<UndoEntry>(2).also { undo = it }
                            list.add(UndoEntry(true, "", defaultNs))
                            defaultNs = decodeEntities(value).trim()
                        }
                        name.startsWith("xmlns:") && name.length > 6 -> {
                            hasAnyDeclaration = true
                            val prefix = name.substring(6)
                            val list = undo ?: ArrayList<UndoEntry>(2).also { undo = it }
                            list.add(UndoEntry(false, prefix, bindings[prefix]))
                            val uri = decodeEntities(value).trim()
                            if (uri.isEmpty()) bindings.remove(prefix) else bindings[prefix] = uri
                        }
                    }
                }
            }
            undoStack.addLast(undo ?: emptyList())
        }

        fun popElement() {
            val entries = undoStack.removeLastOrNull() ?: return
            for (i in entries.lastIndex downTo 0) {
                val e = entries[i]
                if (e.isDefault) {
                    defaultNs = e.previousUri.orEmpty()
                } else if (e.previousUri == null) {
                    bindings.remove(e.prefix)
                } else {
                    bindings[e.prefix] = e.previousUri
                }
            }
        }

        fun resolvePrefix(prefix: String): String? = when (prefix) {
            "xml" -> NS_XML
            "xmlns" -> NS_XMLNS
            else -> bindings[prefix]
        }

        fun resolveElement(rawName: String): Triple<String?, String, String?> {
            val colon = rawName.indexOf(':')
            if (colon < 0) {
                return Triple(defaultNs.takeIf { it.isNotEmpty() }, rawName, null)
            }
            val prefix = rawName.substring(0, colon)
            val local = rawName.substring(colon + 1)
            return Triple(resolvePrefix(prefix), local, prefix)
        }
    }

    private fun isOcfElement(uri: String?, prefix: String?, local: String, expected: String, allowNamespaceLess: Boolean): Boolean =
        when {
            uri == NS_OCF -> local == expected
            allowNamespaceLess && prefix == null && uri == null -> local.equals(expected, ignoreCase = true)
            else -> false
        }

    private fun isOpfElement(uri: String?, prefix: String?, local: String, expected: String, allowNamespaceLess: Boolean): Boolean =
        when {
            uri == NS_OPF -> local == expected
            prefix == null && uri != null && uri in LEGACY_OPF_NAMESPACES -> local == expected
            allowNamespaceLess && prefix == null && uri == null -> local.equals(expected, ignoreCase = true)
            else -> false
        }

    private fun isDcElement(uri: String?, prefix: String?, local: String, expected: String, allowNamespaceLess: Boolean): Boolean =
        when {
            uri == NS_DC -> local == expected
            allowNamespaceLess && uri == null && (prefix == null || prefix == "dc") -> local.equals(expected, ignoreCase = true)
            else -> false
        }

    private inline fun forEachAttr(attrs: String, onAttr: (name: String, value: String) -> Unit) {
        var i = 0
        val len = attrs.length
        while (i < len) {
            while (i < len && attrs[i].isWhitespace()) i++
            if (i >= len) break
            val nameStart = i
            while (i < len && !attrs[i].isWhitespace() && attrs[i] != '=') i++
            if (i == nameStart) {
                i++
                continue
            }
            val name = attrs.substring(nameStart, i)
            while (i < len && attrs[i].isWhitespace()) i++
            if (i >= len || attrs[i] != '=') continue
            i++
            while (i < len && attrs[i].isWhitespace()) i++
            if (i >= len) break
            val quote = attrs[i]
            if (quote == '"' || quote == '\'') {
                i++
                val valStart = i
                val valEnd = attrs.indexOf(quote, valStart)
                if (valEnd < 0) break
                onAttr(name, attrs.substring(valStart, valEnd))
                i = valEnd + 1
            } else {
                while (i < len && !attrs[i].isWhitespace()) i++
            }
        }
    }

    private fun resolveOpfRoleAttr(attrs: String, scope: XmlNamespaceScope, allowNamespaceLess: Boolean): String? {
        var nsRole: String? = null
        var plainRole: String? = null
        forEachAttr(attrs) { name, value ->
            val trimmed = value.trim().takeIf { it.isNotEmpty() } ?: return@forEachAttr
            val colon = name.indexOf(':')
            if (colon < 0) {
                if (plainRole == null && name.equals("role", ignoreCase = allowNamespaceLess)) {
                    plainRole = trimmed
                }
            } else {
                val prefix = name.substring(0, colon)
                val local = name.substring(colon + 1)
                if (local == "role") {
                    val uri = scope.resolvePrefix(prefix)
                    if (nsRole == null && (uri == NS_OPF || (allowNamespaceLess && uri == null && prefix == "opf"))) {
                        nsRole = trimmed
                    }
                }
            }
        }
        return nsRole ?: plainRole
    }

    private fun isSupportedSpineMediaType(mediaType: String, href: String): Boolean {
        val mt = mediaType.trim().lowercase()
        if (mt.isEmpty() || mt == "application/xhtml+xml" || mt == "text/html" || mt == "application/html+xml") {
            return true
        }
        if (mt == "application/xml" || mt == "text/xml") {
            val lowerHref = href.lowercase()
            return lowerHref.endsWith(".xhtml") || lowerHref.endsWith(".html") || lowerHref.endsWith(".htm")
        }
        return false
    }

    private fun resolveManifestFallback(
        start: ManifestEntry,
        manifest: Map<String, ManifestEntry>,
        fallbackResolutions: MutableMap<String, String>,
        fallbackCycles: MutableList<String>,
        missingFallbacks: MutableList<String>,
    ): ManifestEntry {
        if (isSupportedSpineMediaType(start.mediaType, start.href) || start.fallback == null) {
            return start
        }
        val visited = LinkedHashSet<String>()
        visited.add(start.id)
        var current = start
        while (true) {
            val nextId = current.fallback ?: return start
            if (!visited.add(nextId)) {
                if (start.id !in fallbackCycles) fallbackCycles.add(start.id)
                return start
            }
            val nextItem = manifest[nextId]
            if (nextItem == null) {
                if (nextId !in missingFallbacks) missingFallbacks.add(nextId)
                return start
            }
            if (isSupportedSpineMediaType(nextItem.mediaType, nextItem.href)) {
                fallbackResolutions[start.id] = nextItem.id
                return nextItem
            }
            current = nextItem
        }
    }

    private fun parseDrmProtectedEntries(encryptionXml: String): List<String> {
        val cleaned = RE_COMMENT.replace(encryptionXml, "")
        val drmEntries = ArrayList<String>()
        val reEncData = Regex(
            """<(?:[a-zA-Z_][\w.-]*:)?EncryptedData\b[^>]*>(.*?)</(?:[a-zA-Z_][\w.-]*:)?EncryptedData\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val reMethod = Regex("""<(?:[a-zA-Z_][\w.-]*:)?EncryptionMethod\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        val reCipherRef = Regex("""<(?:[a-zA-Z_][\w.-]*:)?CipherReference\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        for (m in reEncData.findAll(cleaned)) {
            val block = m.groupValues[1]
            val alg = reMethod.find(block)?.let { fastAttr(it.groupValues[1], "Algorithm") }?.trim()?.lowercase()
            if (alg != null && alg in FONT_OBFUSCATION_ALGORITHMS) continue
            val uri = reCipherRef.find(block)?.let { fastAttr(it.groupValues[1], "URI") }
                ?.let { resolvePath("", splitRawHref(it).first) }
                ?.takeIf { it.isNotEmpty() }
            if (uri != null && uri !in drmEntries) drmEntries.add(uri)
        }
        return drmEntries
    }

    private fun extractAllTaggedEntries(xml: String, tagName: String): List<Triple<String?, String, String>> {
        val out = ArrayList<Triple<String?, String, String>>()
        val openNeedle = "<$tagName"
        val closeNeedle = "</$tagName>"
        var pos = 0
        val len = xml.length
        while (pos < len) {
            val open = xml.indexOf(openNeedle, pos, ignoreCase = true)
            if (open < 0) break
            val afterTag = open + openNeedle.length
            if (afterTag < len && !xml[afterTag].isWhitespace() && xml[afterTag] != '>' && xml[afterTag] != '/') {
                pos = afterTag
                continue
            }
            val gt = xml.indexOf('>', afterTag)
            if (gt < 0) break
            val attrs = xml.substring(afterTag, gt)
            if (attrs.trimEnd().endsWith("/")) {
                pos = gt + 1
                continue
            }
            val close = findCloseTagOutsideSpecial(xml, gt + 1, closeNeedle)
            if (close < 0) break
            val text = extractXmlTextContent(xml.substring(gt + 1, close))
            if (text.isNotEmpty()) {
                val id = fastAttr(attrs, "id")?.trim()?.takeIf { it.isNotEmpty() }
                out.add(Triple(id, attrs, text))
            }
            pos = close + closeNeedle.length
        }
        return out
    }

    private fun extractAllTaggedValues(xml: String, tagName: String): List<Pair<String?, String>> =
        extractAllTaggedEntries(xml, tagName).map { (id, _, text) -> id to text }

    private inline fun scanTagElements(xml: String, tagName: String, onElement: (String, String) -> Unit) {
        val openNeedle = "<$tagName"
        val closeNeedle = "</$tagName>"
        var pos = 0
        val len = xml.length
        while (pos < len) {
            val open = xml.indexOf(openNeedle, pos, ignoreCase = true)
            if (open < 0) break
            val afterTag = open + openNeedle.length
            if (afterTag < len && !xml[afterTag].isWhitespace() && xml[afterTag] != '>' && xml[afterTag] != '/') {
                pos = afterTag
                continue
            }
            val gt = xml.indexOf('>', afterTag)
            if (gt < 0) break
            val attrs = xml.substring(afterTag, gt)
            if (attrs.trimEnd().endsWith("/")) {
                pos = gt + 1
                continue
            }
            val close = findCloseTagOutsideSpecial(xml, gt + 1, closeNeedle)
            if (close < 0) break
            val text = extractXmlTextContent(xml.substring(gt + 1, close))
            onElement(attrs, text)
            pos = close + closeNeedle.length
        }
    }

    private fun tagNameEquals(xml: String, nameStart: Int, nameEnd: Int, expected: String): Boolean =
        nameEnd - nameStart == expected.length && xml.regionMatches(nameStart, expected, 0, expected.length, ignoreCase = true)

    private fun findTagEnd(xml: String, from: Int, limit: Int): Int {
        var quote = '\u0000'
        var i = from
        while (i < limit) {
            val ch = xml[i]
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> quote = ch
                    '>' -> return i
                }
            }
            i++
        }
        return -1
    }

    private fun findDeclarationEnd(xml: String, from: Int, limit: Int): Int {
        var quote = '\u0000'
        var bracketDepth = 0
        var i = from
        while (i < limit) {
            if (quote == '\u0000' && bracketDepth > 0 && i + 4 <= limit && xml.startsWith("<!--", i)) {
                val commentEnd = xml.indexOf("-->", i + 4)
                if (commentEnd < 0 || commentEnd + 3 > limit) return -1
                i = commentEnd + 3
                continue
            }
            val ch = xml[i]
            if (quote != '\u0000') {
                if (ch == quote) quote = '\u0000'
            } else {
                when (ch) {
                    '"', '\'' -> quote = ch
                    '[' -> bracketDepth++
                    ']' -> if (bracketDepth > 0) bracketDepth--
                    '>' -> if (bracketDepth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    /**
     * Single-pass linear XML tag scanner that skips comments (`<!--...-->`), CDATA sections
     * (`<![CDATA[...]]>`), processing instructions (`<?...?>`), and declarations (`<!...>`)
     * while respecting quoted attribute values so `>` inside attributes never terminates a tag.
     */
    private inline fun forEachXmlTagEvent(
        xml: String,
        start: Int = 0,
        end: Int = xml.length,
        onTag: (
            isClosing: Boolean,
            isSelfClosing: Boolean,
            nameStart: Int,
            nameEnd: Int,
            attrsEnd: Int,
            tagStart: Int,
            tagEnd: Int,
        ) -> Unit,
    ) {
        var pos = start
        while (pos < end) {
            val lt = xml.indexOf('<', pos)
            if (lt < 0 || lt >= end) break
            if (lt + 1 >= end) break
            when (xml[lt + 1]) {
                '!' -> {
                    when {
                        lt + 4 <= end && xml.startsWith("<!--", lt) -> {
                            val commentEnd = xml.indexOf("-->", lt + 4)
                            if (commentEnd < 0 || commentEnd + 3 > end) break
                            pos = commentEnd + 3
                        }
                        lt + 9 <= end && xml.startsWith("<![CDATA[", lt) -> {
                            val cdataEnd = xml.indexOf("]]>", lt + 9)
                            if (cdataEnd < 0 || cdataEnd + 3 > end) break
                            pos = cdataEnd + 3
                        }
                        else -> {
                            val declEnd = findDeclarationEnd(xml, lt + 2, end)
                            if (declEnd < 0) break
                            pos = declEnd + 1
                        }
                    }
                }
                '?' -> {
                    val piEnd = xml.indexOf("?>", lt + 2)
                    if (piEnd < 0 || piEnd + 2 > end) break
                    pos = piEnd + 2
                }
                else -> {
                    val isClosing = xml[lt + 1] == '/'
                    val nameStart = if (isClosing) lt + 2 else lt + 1
                    var nameEnd = nameStart
                    while (nameEnd < end) {
                        val ch = xml[nameEnd]
                        if (ch.isWhitespace() || ch == '>' || ch == '/') break
                        nameEnd++
                    }
                    if (nameEnd == nameStart) {
                        pos = lt + 1
                        continue
                    }
                    val gt = findTagEnd(xml, nameEnd, end)
                    if (gt < 0) break
                    var attrsEnd = gt
                    var isSelfClosing = false
                    if (!isClosing) {
                        var back = gt - 1
                        while (back >= nameEnd && xml[back].isWhitespace()) back--
                        if (back >= nameEnd && xml[back] == '/') {
                            isSelfClosing = true
                            attrsEnd = back
                        }
                    }
                    onTag(isClosing, isSelfClosing, nameStart, nameEnd, attrsEnd, lt, gt + 1)
                    pos = gt + 1
                }
            }
        }
    }

    private inline fun scanTags(xml: String, start: Int, end: Int, tagName: String, onTag: (String) -> Unit) {
        forEachXmlTagEvent(xml, start, end) { isClosing, _, nameStart, nameEnd, attrsEnd, _, _ ->
            if (!isClosing && tagNameEquals(xml, nameStart, nameEnd, tagName)) {
                onTag(xml.substring(nameEnd, attrsEnd))
            }
        }
    }

    private fun fastAttr(attrs: String, name: String): String? {
        var pos = 0
        val len = attrs.length
        val nLen = name.length
        while (pos < len) {
            val idx = attrs.indexOf(name, pos, ignoreCase = true)
            if (idx < 0) return null
            val beforeOk = idx == 0 || attrs[idx - 1].isWhitespace()
            var p = idx + nLen
            while (p < len && attrs[p].isWhitespace()) p++
            if (beforeOk && p < len && attrs[p] == '=') {
                p++
                while (p < len && attrs[p].isWhitespace()) p++
                if (p < len && (attrs[p] == '"' || attrs[p] == '\'')) {
                    val quote = attrs[p++]
                    val endQ = attrs.indexOf(quote, p)
                    if (endQ >= p) return attrs.substring(p, endQ)
                }
            }
            pos = idx + nLen
        }
        return null
    }

    private fun findAttrValue(xml: String, name: String): String? = fastAttr(xml, name)

    private fun hasToken(props: String, token: String): Boolean {
        if (props.isEmpty() || token.isEmpty()) return false
        val text = if ('&' in props) decodeEntities(props) else props
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            while (i < n && !text[i].isWhitespace()) i++
            if (i - start == token.length && text.regionMatches(start, token, 0, token.length, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun extractTagText(xml: String, tagName: String): String? {
        val open = xml.indexOf("<$tagName", ignoreCase = true)
        if (open < 0) return null
        val gt = xml.indexOf('>', open)
        if (gt < 0) return null
        val close = findCloseTagOutsideSpecial(xml, gt + 1, "</$tagName>")
        if (close < 0) return null
        return extractXmlTextContent(xml.substring(gt + 1, close)).takeIf { it.isNotEmpty() }
    }

    /** Strips XML comments (`<!--...-->`) outside `<![CDATA[...]]>` sections so literal comment-like text inside CDATA is preserved. */
    private fun stripXmlCommentsOutsideCdata(xml: String): String {
        if ("<!--" !in xml) return xml
        val sb = StringBuilder(xml.length)
        var pos = 0
        val len = xml.length
        while (pos < len) {
            val lt = xml.indexOf('<', pos)
            if (lt < 0) {
                sb.append(xml, pos, len)
                break
            }
            sb.append(xml, pos, lt)
            when {
                xml.startsWith("<![CDATA[", lt) -> {
                    val end = xml.indexOf("]]>", lt + 9)
                    if (end < 0) {
                        sb.append(xml, lt, len)
                        break
                    }
                    sb.append(xml, lt, end + 3)
                    pos = end + 3
                }
                xml.startsWith("<!--", lt) -> {
                    val end = xml.indexOf("-->", lt + 4)
                    if (end < 0) break
                    pos = end + 3
                }
                else -> {
                    sb.append('<')
                    pos = lt + 1
                }
            }
        }
        return sb.toString()
    }

    /** Finds [closeNeedle] starting at [from], skipping `<![CDATA[...]]>`, `<!--...-->`, and `<?...?>`. */
    private fun findCloseTagOutsideSpecial(xml: String, from: Int, closeNeedle: String): Int {
        var pos = from
        val len = xml.length
        while (pos < len) {
            val lt = xml.indexOf('<', pos)
            if (lt < 0) return -1
            when {
                xml.startsWith("<![CDATA[", lt) -> {
                    val end = xml.indexOf("]]>", lt + 9)
                    if (end < 0) return -1
                    pos = end + 3
                }
                xml.startsWith("<!--", lt) -> {
                    val end = xml.indexOf("-->", lt + 4)
                    if (end < 0) return -1
                    pos = end + 3
                }
                xml.startsWith("<?", lt) -> {
                    val end = xml.indexOf("?>", lt + 2)
                    if (end < 0) return -1
                    pos = end + 2
                }
                xml.regionMatches(lt, closeNeedle, 0, closeNeedle.length, ignoreCase = true) -> return lt
                else -> pos = lt + 1
            }
        }
        return -1
    }

    /**
     * Extracts XML character data from a metadata element body:
     * - `<![CDATA[...]]>` text is kept verbatim (no entity decoding, no comment/PI stripping).
     * - XML comments (`<!--...-->`) and processing instructions (`<?...?>`) are omitted.
     * - Ordinary character data spans are single-pass entity-decoded.
     */
    private fun extractXmlTextContent(rawInner: String): String {
        if ("<![CDATA[" !in rawInner && "<!--" !in rawInner && "<?" !in rawInner) {
            return RE_WS.replace(decodeEntities(rawInner), " ").trim()
        }
        val sb = StringBuilder(rawInner.length)
        var pos = 0
        val len = rawInner.length
        while (pos < len) {
            val lt = rawInner.indexOf('<', pos)
            if (lt < 0) {
                sb.append(decodeEntities(rawInner.substring(pos, len)))
                break
            }
            if (lt > pos) {
                sb.append(decodeEntities(rawInner.substring(pos, lt)))
            }
            when {
                rawInner.startsWith("<![CDATA[", lt) -> {
                    val end = rawInner.indexOf("]]>", lt + 9)
                    if (end < 0) {
                        sb.append(rawInner, lt + 9, len)
                        break
                    }
                    sb.append(rawInner, lt + 9, end)
                    pos = end + 3
                }
                rawInner.startsWith("<!--", lt) -> {
                    val end = rawInner.indexOf("-->", lt + 4)
                    if (end < 0) break
                    pos = end + 3
                }
                rawInner.startsWith("<?", lt) -> {
                    val end = rawInner.indexOf("?>", lt + 2)
                    if (end < 0) break
                    pos = end + 2
                }
                else -> {
                    sb.append('<')
                    pos = lt + 1
                }
            }
        }
        return RE_WS.replace(sb.toString(), " ").trim()
    }

    private const val MAX_TEXT_ENTRY_BYTES = 16 * 1024 * 1024
    private const val MAX_BINARY_ENTRY_BYTES = 32 * 1024 * 1024
    private val RE_NAV_OL_TOKEN = Regex(
            """<ol\b[^>]*>|</ol>|<a\b([^>]*)>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
    private val RE_NAV_TOC_OPEN = Regex("""<nav\b[^>]*\b(?:epub:)?type\s*=\s*["'][^"']*\btoc\b[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val RE_NCX_TOKEN = Regex(
        """(</(?:[a-zA-Z_][\w.-]*:)?navPoint\s*>)|(<(?:[a-zA-Z_][\w.-]*:)?navPoint\b[^>]*>)|<(?:[a-zA-Z_][\w.-]*:)?text\b[^>]*>(.*?)</(?:[a-zA-Z_][\w.-]*:)?text\s*>|<(?:[a-zA-Z_][\w.-]*:)?content\b([^>]*)/?>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_NCX_NAVMAP_OPEN = Regex("""<(?:[a-zA-Z_][\w.-]*:)?navMap\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val RE_NCX_NAVMAP_CLOSE = Regex("""</(?:[a-zA-Z_][\w.-]*:)?navMap\s*>""", RegexOption.IGNORE_CASE)
    private val RE_NCX_PAGELIST_OPEN = Regex("""<(?:[a-zA-Z_][\w.-]*:)?pageList\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val RE_NCX_PAGELIST_CLOSE = Regex("""</(?:[a-zA-Z_][\w.-]*:)?pageList\s*>""", RegexOption.IGNORE_CASE)
    private val RE_NCX_PAGETARGET_TOKEN = Regex(
        """(</(?:[a-zA-Z_][\w.-]*:)?pageTarget\s*>)|<(?:[a-zA-Z_][\w.-]*:)?pageTarget\b([^>]*)>|<(?:[a-zA-Z_][\w.-]*:)?text\b[^>]*>(.*?)</(?:[a-zA-Z_][\w.-]*:)?text\s*>|<(?:[a-zA-Z_][\w.-]*:)?content\b([^>]*)/?>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_CSS_COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val RE_DECLARED_CHARSET = Regex("""(?:encoding|charset)\s*=\s*["']?([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
    private val RE_ENTITY = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")

    private fun readStreamBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("EPUB entry exceeds $maxBytes bytes")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // R659: Detect BOM-less UTF-16LE/BE XML declaration signatures ("<?xml") before single-byte scan
        if (bytes.size >= 10 && (bytes.size and 1) == 0) {
            if (bytes[0] == '<'.code.toByte() && bytes[1] == 0.toByte() &&
                bytes[2] == '?'.code.toByte() && bytes[3] == 0.toByte() &&
                bytes[4] == 'x'.code.toByte() && bytes[5] == 0.toByte() &&
                bytes[6] == 'm'.code.toByte() && bytes[7] == 0.toByte() &&
                bytes[8] == 'l'.code.toByte() && bytes[9] == 0.toByte()
            ) {
                return String(bytes, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0.toByte() && bytes[1] == '<'.code.toByte() &&
                bytes[2] == 0.toByte() && bytes[3] == '?'.code.toByte() &&
                bytes[4] == 0.toByte() && bytes[5] == 'x'.code.toByte() &&
                bytes[6] == 0.toByte() && bytes[7] == 'm'.code.toByte() &&
                bytes[8] == 0.toByte() && bytes[9] == 'l'.code.toByte()
            ) {
                return String(bytes, Charsets.UTF_16BE)
            }
        }
        val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.ISO_8859_1)
        val declared = RE_DECLARED_CHARSET.find(head)?.groupValues?.getOrNull(1)?.trim()
        if (!declared.isNullOrEmpty() && !declared.equals("utf-8", ignoreCase = true)) {
            try {
                return String(bytes, java.nio.charset.Charset.forName(declared))
            } catch (_: Throwable) {
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun readEntryText(zip: ZipFile, path: String): String? {
        val entry = zip.getEntry(path)
            ?: zip.entries().asSequence().firstOrNull { it.name.equals(path, ignoreCase = true) }
            ?: return null
        val bytes = readStreamBounded(zip.getInputStream(entry), MAX_TEXT_ENTRY_BYTES)
        return decodeTextBytes(bytes)
    }

    fun extractEntryBytes(zip: ZipFile, entryPath: String): ByteArray? {
        val entry = zip.getEntry(entryPath)
            ?: zip.entries().asSequence().firstOrNull { it.name.equals(entryPath, ignoreCase = true) }
            ?: return null
        return readStreamBounded(zip.getInputStream(entry), MAX_BINARY_ENTRY_BYTES)
    }

    private fun parentDir(path: String): String {
        val idx = path.lastIndexOf('/')
        return if (idx >= 0) path.substring(0, idx) else ""
    }

    private fun resolvePath(baseDir: String, href: String): String {
        val combined = if (baseDir.isEmpty()) href else "$baseDir/$href"
        val stack = ArrayDeque<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    /**
     * Splits a raw EPUB URI attribute into `(decodedPath, decodedFragment)` by separating
     * on the raw `#` delimiter *before* percent-decoding so `%23` inside filenames stays literal (#3).
     */
    fun splitRawHref(rawHref: String): Pair<String, String?> {
        val unescaped = decodeEntities(rawHref).trim()
        val hashIdx = unescaped.indexOf('#')
        val beforeHash = if (hashIdx >= 0) unescaped.substring(0, hashIdx) else unescaped
        val frag = if (hashIdx >= 0) {
            decodeHref(unescaped.substring(hashIdx + 1)).takeIf { it.isNotBlank() }
        } else {
            null
        }
        val queryIdx = beforeHash.indexOf('?')
        val rawPath = if (queryIdx >= 0) beforeHash.substring(0, queryIdx) else beforeHash
        return decodeHref(rawPath) to frag
    }

    /**
     * RFC 3986 percent-decoding that preserves literal '+' and non-BMP Unicode surrogate pairs
     * (e.g. emoji in EPUB filenames) by decoding only contiguous `%XX` byte runs as UTF-8 (#3).
     */
    fun decodeHref(href: String): String {
        if ('%' !in href) return href
        val sb = StringBuilder(href.length)
        val pctBytes = java.io.ByteArrayOutputStream(16)
        var i = 0
        val n = href.length
        while (i < n) {
            if (href[i] == '%' && i + 2 < n) {
                val hi = Character.digit(href[i + 1], 16)
                val lo = Character.digit(href[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    pctBytes.reset()
                    while (i + 2 < n && href[i] == '%') {
                        val h = Character.digit(href[i + 1], 16)
                        val l = Character.digit(href[i + 2], 16)
                        if (h < 0 || l < 0) break
                        pctBytes.write((h shl 4) or l)
                        i += 3
                    }
                    sb.append(String(pctBytes.toByteArray(), Charsets.UTF_8))
                    continue
                }
            }
            sb.append(href[i])
            i++
        }
        return sb.toString()
    }

    /** Single-pass XML/HTML entity decoder so `&amp;lt;` safely decodes to `&lt;` (never `<`). */
    fun decodeEntities(input: String): String {
        if ('&' !in input) return input
        return RE_ENTITY.replace(input) { m ->
            val name = m.groupValues[1]
            if (name.startsWith("#")) {
                val raw = name.substring(1)
                val code = if (raw.startsWith("x", ignoreCase = true)) {
                    raw.substring(1).toIntOrNull(16)
                } else {
                    raw.toIntOrNull(10)
                }
                if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else m.value
            } else {
                when (name) {
                    "nbsp" -> " "
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    "mdash" -> "—"
                    "ndash" -> "–"
                    "hellip" -> "…"
                    "laquo" -> "«"
                    "raquo" -> "»"
                    "ldquo" -> "“"
                    "rdquo" -> "”"
                    "lsquo" -> "‘"
                    "rsquo" -> "’"
                    "shy" -> ""
                    else -> m.value
                }
            }
        }
    }
}

/**
 * Remaps legacy bookmark & resume block indices across parser version upgrades (#30)
 * and resolves default linear reading order skipping `linear="no"` appendices (#40).
 */
object BookmarkRemapper {
    fun remapBlockIndex(blocks: List<ReaderBlock>, savedBlockIndex: Int, excerpt: String?): Int {
        if (blocks.isEmpty()) return 0
        val clamped = savedBlockIndex.coerceIn(0, blocks.lastIndex)
        val needle = excerpt?.trim()?.take(80).orEmpty()
        if (needle.length < 4) return clamped
        val currentText = blocks[clamped].text.trim()
        if (currentText.startsWith(needle, ignoreCase = true) || currentText.contains(needle, ignoreCase = true)) {
            return clamped
        }
        var bestIdx = -1
        var bestDist = Int.MAX_VALUE
        for (i in blocks.indices) {
            val t = blocks[i].text.trim()
            if (t.isEmpty()) continue
            if (t.startsWith(needle, ignoreCase = true) || t.contains(needle, ignoreCase = true) || needle.startsWith(t, ignoreCase = true)) {
                val dist = kotlin.math.abs(i - clamped)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
        }
        return if (bestIdx >= 0) bestIdx else clamped
    }

    fun nextLinearIndex(spine: List<SpineItem>, currentIndex: Int, delta: Int): Int? {
        if (spine.isEmpty() || delta == 0) return null
        val step = if (delta > 0) 1 else -1
        var idx = currentIndex + step
        while (idx in spine.indices) {
            if (spine[idx].linear) return idx
            idx += step
        }
        return null
    }
}
