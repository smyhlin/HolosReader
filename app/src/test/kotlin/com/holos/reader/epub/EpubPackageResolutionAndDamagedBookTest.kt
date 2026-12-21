package com.holos.reader.epub

import com.holos.reader.tts.NarrationPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Deterministic EPUB 2/3 package resolution, fallback chain/cycle, metadata fidelity,
 * DRM vs font-obfuscation distinction, and damaged-book recovery fixtures (#183, #184, #206).
 */
class EpubPackageResolutionAndDamagedBookTest {

    @Test
    fun multipleRootfilesSelectsFirstExistingOpfAndIgnoresComments() {
        val epub = buildEpub(
            "two-rootfiles",
            mapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <!-- <rootfile full-path="DECOY/wrong.opf" media-type="application/oebps-package+xml"/> -->
                      <rootfiles>
                        <rootfile full-path="META-INF/manifest.xml" media-type="application/xml"/>
                        <rootfile full-path="OEBPS/primary.opf" media-type="application/oebps-package+xml"/>
                        <rootfile full-path="ALT/secondary.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent(),
                "OEBPS/primary.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Primary Rendition</dc:title>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "ALT/secondary.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Secondary Rendition</dc:title>
                      </metadata>
                      <manifest>
                        <item id="a1" href="alt.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="a1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><p>Основна версія.</p></body></html>",
                "ALT/alt.xhtml" to "<html><body><p>Альтернативна версія.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("Primary Rendition", meta.title)
            assertEquals("OEBPS/primary.opf", meta.diagnostics.selectedRootfile)
            assertEquals(
                listOf("META-INF/manifest.xml", "OEBPS/primary.opf", "ALT/secondary.opf"),
                meta.diagnostics.renditionRootfiles,
            )
            assertEquals(1, meta.spine.size)
            assertEquals("OEBPS/ch1.xhtml", meta.spine[0].href)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun repeatedManifestAndSpineTargetsPreserveOrderAndHrefOccurrence() {
        val epub = buildEpub(
            "repeated-targets",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Repeated Targets</dc:title>
                      </metadata>
                      <manifest>
                        <item id="shared_a" href="shared.xhtml" media-type="application/xhtml+xml"/>
                        <item id="shared_b" href="shared.xhtml" media-type="application/xhtml+xml"/>
                        <item id="mid" href="mid.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="shared_a"/>
                        <itemref idref="mid"/>
                        <itemref idref="shared_a"/>
                        <itemref idref="shared_b"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/shared.xhtml" to "<html><body><p>Повторюваний розділ із текстом.</p></body></html>",
                "OEBPS/mid.xhtml" to "<html><body><p>Середній розділ.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(4, meta.spine.size)
            assertEquals(
                listOf("OEBPS/shared.xhtml", "OEBPS/mid.xhtml", "OEBPS/shared.xhtml", "OEBPS/shared.xhtml"),
                meta.spine.map { it.href },
            )
            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[3])
            val locOcc2 = PublicationLocatorResolver.capture(
                publicationId = "book-rep",
                contentSha256 = "sha-rep",
                spine = meta.spine,
                spineIndex = 3,
                blocks = blocks,
                blockIndex = 0,
            )
            assertEquals(2, locOcc2.hrefOccurrence)
            val resolved = PublicationLocatorResolver.resolve(
                locator = locOcc2,
                currentPublicationId = "book-rep",
                currentContentSha256 = "sha-rep",
                spine = meta.spine,
                chapterBlocksProvider = { idx -> EpubStreamingParser.parseChapterBlocks(epub, meta.spine[idx]) },
            )
            assertTrue(resolved is LocatorResolution.Exact)
            assertEquals(3, (resolved as LocatorResolution.Exact).spineIndex)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun manifestFallbackChainResolvesAndCycleOrMissingFallbackTerminatesSafely() {
        val epub = buildEpub(
            "fallback-chain-and-cycle",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "OEBPS/package.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Fallback Resolution</dc:title>
                      </metadata>
                      <manifest>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="hop1" href="custom1.xml" media-type="application/x-custom+xml" fallback="hop2"/>
                        <item id="hop2" href="custom2.svg" media-type="image/svg+xml" fallback="final_html"/>
                        <item id="final_html" href="resolved.xhtml" media-type="application/xhtml+xml"/>
                        <item id="cyc_a" href="cyc_a.xml" media-type="application/x-custom+xml" fallback="cyc_b"/>
                        <item id="cyc_b" href="cyc_b.xml" media-type="application/x-custom+xml" fallback="cyc_a"/>
                        <item id="dangling" href="dangling.xml" media-type="application/x-custom+xml" fallback="no_such_id"/>
                      </manifest>
                      <spine>
                        <itemref idref="hop1"/>
                        <itemref idref="cyc_a"/>
                        <itemref idref="dangling"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/nav.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                      <nav epub:type="toc"><ol>
                        <li><a href="custom1.xml">Via Original Custom Href</a></li>
                      </ol></nav>
                    </body></html>
                """.trimIndent(),
                "OEBPS/custom1.xml" to "<custom>ignored</custom>",
                "OEBPS/resolved.xhtml" to "<html><body><h1>Fallback Chapter</h1><p>Readable XHTML fallback.</p></body></html>",
                "OEBPS/cyc_a.xml" to "<custom/>",
                "OEBPS/dangling.xml" to "<custom/>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(3, meta.spine.size)
            assertEquals("OEBPS/resolved.xhtml", meta.spine[0].href)
            assertEquals("application/xhtml+xml", meta.spine[0].mediaType)
            assertEquals("final_html", meta.diagnostics.fallbackResolutions["hop1"])
            assertEquals(1, meta.toc.size)
            assertEquals(0, meta.toc[0].spineIndex)

            assertEquals(listOf("cyc_a"), meta.diagnostics.fallbackCycles)
            assertEquals(listOf("no_such_id"), meta.diagnostics.missingFallbacks)
            assertEquals("OEBPS/cyc_a.xml", meta.spine[1].href)
            assertEquals("OEBPS/dangling.xml", meta.spine[2].href)

            val blocks = EpubStreamingParser.parseChapterBlocks(epub, meta.spine[0])
            assertEquals(listOf("Fallback Chapter", "Readable XHTML fallback."), blocks.map { it.text })
            assertEquals(listOf(0, 1), NarrationPlan.spokenBlockIds(blocks))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun truthfulOpf3MetadataRefinementsAndDrmVsFontObfuscationDistinction() {
        val epub = buildEpub(
            "truthful-metadata-drm",
            mapOf(
                "META-INF/container.xml" to containerXml("OEBPS/package.opf"),
                "META-INF/encryption.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                                xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                      <enc:EncryptedData>
                        <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                        <enc:CipherData><enc:CipherReference URI="OEBPS/fonts/book.otf"/></enc:CipherData>
                      </enc:EncryptedData>
                      <enc:EncryptedData>
                        <enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/>
                        <enc:CipherData><enc:CipherReference URI="OEBPS/protected.xhtml"/></enc:CipherData>
                      </enc:EncryptedData>
                    </encryption>
                """.trimIndent(),
                "OEBPS/package.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0" unique-identifier="uid-primary">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
                        <!-- <dc:title>Commented Decoy Title</dc:title> -->
                        <dc:identifier id="uid-isbn">urn:isbn:9780000000000</dc:identifier>
                        <dc:identifier id="uid-primary">urn:uuid:12345678-1234-1234-1234-1234567890ab</dc:identifier>
                        <dc:title id="t-sub">Підзаголовок видання</dc:title>
                        <meta refines="#t-sub" property="title-type">subtitle</meta>
                        <dc:title id="t-main">Головна Назва</dc:title>
                        <meta refines="#t-main" property="title-type">main</meta>
                        <dc:creator id="c-ed" opf:role="edt">Редактор Іван</dc:creator>
                        <dc:creator id="c-aut">Авторка Марія</dc:creator>
                        <meta refines="#c-aut" property="role">aut</meta>
                        <dc:contributor id="c-trl">Перекладач Олег</dc:contributor>
                        <meta refines="#c-trl" property="role">trl</meta>
                        <dc:language>uk-UA</dc:language>
                        <dc:language>en-US</dc:language>
                        <meta property="belongs-to-collection">Хроніки Тестування</meta>
                      </metadata>
                      <manifest>
                        <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1.xhtml" to "<html><body><p>Текст розділу.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals("Головна Назва", meta.title)
            assertEquals(listOf("Підзаголовок видання"), meta.alternateTitles)
            assertEquals("Авторка Марія", meta.author)
            assertEquals(3, meta.contributors.size)
            assertEquals("edt", meta.contributors[0].role)
            assertEquals("aut", meta.contributors[1].role)
            assertEquals("trl", meta.contributors[2].role)
            assertEquals("urn:uuid:12345678-1234-1234-1234-1234567890ab", meta.uniqueIdentifier)
            assertEquals(
                listOf("urn:isbn:9780000000000", "urn:uuid:12345678-1234-1234-1234-1234567890ab"),
                meta.identifiers,
            )
            assertEquals("uk-UA", meta.language)
            assertEquals(listOf("uk-UA", "en-US"), meta.languages)
            assertEquals(listOf("Хроніки Тестування"), meta.collections)

            assertTrue(meta.diagnostics.hasEncryptionXml)
            assertEquals(listOf("OEBPS/protected.xhtml"), meta.diagnostics.drmProtectedEntries)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun damagedBookDistinguishesValidEmptyChapterFromMissingXhtmlAndResolvesFallback() {
        val epub = buildEpub(
            "damaged-book-contract",
            mapOf(
                "META-INF/container.xml" to """
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/>
                        <rootfile full-path="ALT/package.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent(),
                "OEBPS/package.opf" to """
                    <package xmlns="http://www.idpf.org/opf/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Damaged Book Contract</dc:title>
                        <dc:language>uk</dc:language>
                      </metadata>
                      <manifest>
                        <item id="c1" href="ch1_ok.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c2" href="ch2_empty.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c3" href="ch3_missing.xhtml" media-type="application/xhtml+xml"/>
                        <item id="c4_custom" href="ch4_custom.xml" media-type="application/x-custom+xml" fallback="c4_html"/>
                        <item id="c4_html" href="ch4_ok.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine>
                        <itemref idref="c1"/>
                        <itemref idref="c2"/>
                        <itemref idref="c3"/>
                        <itemref idref="c4_custom"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/ch1_ok.xhtml" to "<html><body><h1>Глава 1</h1><p>Контрольний компас.</p></body></html>",
                "OEBPS/ch2_empty.xhtml" to "<html><body></body></html>",
                "OEBPS/ch4_custom.xml" to "<custom>unsupported</custom>",
                "OEBPS/ch4_ok.xhtml" to "<html><body><p>Резервний розділ.</p></body></html>",
            ),
        )
        try {
            val meta = EpubStreamingParser.parsePackage(epub)
            assertEquals(4, meta.spine.size)
            assertEquals("c4_html", meta.diagnostics.fallbackResolutions["c4_custom"])
            ZipFile(epub).use { zip ->
                val ch0 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[0])
                assertFalse(ch0.missingResource)
                assertEquals(2, ch0.blocks.size)

                val ch1 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[1])
                assertFalse("Valid empty chapter must open cleanly", ch1.missingResource)
                assertTrue(ch1.blocks.isEmpty())

                val ch2 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[2])
                assertTrue("Genuinely missing XHTML must report missingResource=true", ch2.missingResource)
                assertTrue(ch2.blocks.isEmpty())

                val ch3 = EpubStreamingParser.parseChapterWithAnchors(zip, meta.spine[3])
                assertFalse("Fallback XHTML chapter must open cleanly", ch3.missingResource)
                assertEquals(listOf("Резервний розділ."), ch3.blocks.map { it.text })
            }
        } finally {
            epub.delete()
        }
    }

    @Test
    fun r670_importsExplicitlyPrefixedOcfOpfAndDcAndRejectsUnrelatedNamespaces() {
        val navHtml = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
              <body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">White Orchard</a></li></ol></nav></body>
            </html>
        """.trimIndent()
        val ch1Html = "<html><body><h1>White Orchard</h1><p>Readable chapter content.</p></body></html>"
        val decoyHtml = "<html><body><p>Decoy chapter.</p></body></html>"
        val uid = "urn:uuid:white-orchard-670"

        fun makeVariant(name: String, container: String, opf: String, extraEntries: Map<String, String> = emptyMap()): File =
            buildEpub(
                name,
                mapOf(
                    "META-INF/container.xml" to container,
                    "OEBPS/content.opf" to opf,
                    "OEBPS/nav.xhtml" to navHtml,
                    "OEBPS/ch1.xhtml" to ch1Html,
                    "OEBPS/decoy.xhtml" to decoyHtml,
                ) + extraEntries,
            )

        val defaultContainer = containerXml("OEBPS/content.opf")
        val control = makeVariant(
            "r670-control",
            defaultContainer,
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>White Orchard</dc:title>
                    <dc:creator>Iryna Bondar</dc:creator>
                    <dc:language>en</dc:language>
                    <dc:identifier id="uid">$uid</dc:identifier>
                    <dc:description>Summary text</dc:description>
                    <meta property="dcterms:modified">2026-12-01T00:00:00Z</meta>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
        )
        val altDcPrefix = makeVariant(
            "r670-alt-dc",
            defaultContainer,
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:d="http://purl.org/dc/elements/1.1/">
                    <d:title>White Orchard</d:title>
                    <d:creator>Iryna Bondar</d:creator>
                    <d:language>en</d:language>
                    <d:identifier id="uid">$uid</d:identifier>
                    <d:description>Summary text</d:description>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
        )
        val prefixedOpf = makeVariant(
            "r670-prefixed-opf",
            defaultContainer,
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <opf:package xmlns:opf="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" version="3.0" unique-identifier="uid">
                  <opf:metadata>
                    <dc:title id="t-main">White Orchard</dc:title>
                    <opf:meta refines="#t-main" property="title-type">main</opf:meta>
                    <dc:creator opf:role="trl">Translator Name</dc:creator>
                    <dc:creator opf:role="aut">Iryna Bondar</dc:creator>
                    <dc:language>en</dc:language>
                    <dc:identifier id="uid">$uid</dc:identifier>
                    <dc:description>Summary text</dc:description>
                    <opf:meta property="belongs-to-collection" id="s1">Orchard Cycle</opf:meta>
                    <opf:meta refines="#s1" property="collection-type">series</opf:meta>
                    <opf:meta refines="#s1" property="group-position">2.5</opf:meta>
                  </opf:metadata>
                  <opf:manifest>
                    <opf:item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <opf:item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </opf:manifest>
                  <opf:spine>
                    <!-- <opf:itemref idref="c1"/> -->
                    <!-- </opf:spine> -->
                    <opf:itemref idref="c1"/>
                  </opf:spine>
                </opf:package>
            """.trimIndent(),
        )
        val prefixedContainer = makeVariant(
            "r670-prefixed-ocf",
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <ocf:container xmlns:ocf="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                  <ocf:rootfiles>
                    <other:rootfile xmlns:other="http://example.com/other" full-path="DECOY/wrong.opf" media-type="application/oebps-package+xml"/>
                    <ocf:rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                    <ocf:rootfile full-path="ALT/secondary.opf" media-type="application/oebps-package+xml"/>
                  </ocf:rootfiles>
                </ocf:container>
            """.trimIndent(),
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>White Orchard</dc:title>
                    <dc:creator>Iryna Bondar</dc:creator>
                    <dc:language>en</dc:language>
                    <dc:identifier id="uid">$uid</dc:identifier>
                    <dc:description>Summary text</dc:description>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
            extraEntries = mapOf("ALT/secondary.opf" to "<package/>"),
        )
        val reboundAndDecoys = makeVariant(
            "r670-rebound-decoys",
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <c:container xmlns:c="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                  <c:rootfiles>
                    <c:rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </c:rootfiles>
                </c:container>
            """.trimIndent(),
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <p:package xmlns:p="http://www.idpf.org/2007/opf" xmlns:d="http://purl.org/dc/elements/1.1/" version="3.0" unique-identifier="uid">
                  <p:metadata>
                    <x:title xmlns:x="http://example.com/other">Wrong Before Title</x:title>
                    <title>Unprefixed Default Opf Decoy</title>
                    <d:title id="t-main">White Orchard</d:title>
                    <x:scope xmlns:d="http://example.com/unrelated">
                      <d:title>Rebound Competing Title</d:title>
                      <d:creator>Rebound Wrong Author</d:creator>
                    </x:scope>
                    <d:creator>Iryna Bondar</d:creator>
                    <d:language>en</d:language>
                    <d:identifier id="uid">$uid</d:identifier>
                    <p:meta refines="#t-main" property="title-type">main</p:meta>
                  </p:metadata>
                  <p:manifest>
                    <p:item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <p:item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <x:item xmlns:x="http://example.com/other" id="c1" href="decoy.xhtml" media-type="application/xhtml+xml"/>
                  </p:manifest>
                  <p:spine>
                    <p:itemref idref="c1"/>
                    <x:itemref xmlns:x="http://example.com/other" idref="c1"/>
                  </p:spine>
                </p:package>
            """.trimIndent(),
        )
        val legacyNamespaceLess = makeVariant(
            "r670-legacy-no-ns",
            """<?xml version="1.0"?><container version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            """
                <package version="2.0" unique-identifier="uid">
                  <metadata>
                    <dc:title>White Orchard</dc:title>
                    <dc:creator>Iryna Bondar</dc:creator>
                    <dc:language>en</dc:language>
                    <dc:identifier id="uid">$uid</dc:identifier>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>
            """.trimIndent(),
        )

        val all = listOf(control, altDcPrefix, prefixedOpf, prefixedContainer, reboundAndDecoys, legacyNamespaceLess)
        try {
            val expectedPosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                com.holos.reader.remote.SyncWireCodec.editionGroupId("White Orchard", "Iryna Bondar"),
            )
            for ((label, file) in listOf(
                "control" to control,
                "altDcPrefix" to altDcPrefix,
                "prefixedOpf" to prefixedOpf,
                "prefixedContainer" to prefixedContainer,
                "reboundAndDecoys" to reboundAndDecoys,
                "legacyNamespaceLess" to legacyNamespaceLess,
            )) {
                val meta = EpubStreamingParser.parsePackage(file)
                assertEquals("$label title", "White Orchard", meta.title)
                assertEquals("$label author", "Iryna Bondar", meta.author)
                assertEquals("$label language", "en", meta.language)
                assertEquals("$label uid", uid, meta.uniqueIdentifier)
                assertEquals("$label spine size", 1, meta.spine.size)
                assertEquals("$label spine href", "OEBPS/ch1.xhtml", meta.spine[0].href)
                assertEquals("$label toc index", listOf(0), meta.toc.map { it.spineIndex })
                val blocks = EpubStreamingParser.parseChapterBlocks(file, meta.spine[0])
                assertEquals("$label chapter text", listOf("White Orchard", "Readable chapter content."), blocks.map { it.text })
                val actualPosId = com.holos.reader.remote.SyncWireCodec.positionSyncId(
                    com.holos.reader.remote.SyncWireCodec.editionGroupId(meta.title, meta.author),
                )
                assertEquals("$label work identity", expectedPosId, actualPosId)
            }

            // Verify prefixed OPF refinements & multi-rendition rootfiles preserved
            val opfMeta = EpubStreamingParser.parsePackage(prefixedOpf)
            assertEquals("Orchard Cycle", opfMeta.seriesName)
            assertEquals(2.5, opfMeta.seriesIndex!!, 0.0001)
            assertEquals(listOf("Translator Name", "Iryna Bondar"), opfMeta.contributors.map { it.name })
            assertEquals(listOf("trl", "aut"), opfMeta.contributors.map { it.role })

            val ocfMeta = EpubStreamingParser.parsePackage(prefixedContainer)
            assertEquals("OEBPS/content.opf", ocfMeta.diagnostics.selectedRootfile)
            assertEquals(
                listOf("OEBPS/content.opf", "ALT/secondary.opf"),
                ocfMeta.diagnostics.renditionRootfiles,
            )
        } finally {
            all.forEach { it.delete() }
        }
    }

    private fun containerXml(opfPath: String): String =
        """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles></container>"""

    private fun buildEpub(prefix: String, entries: Map<String, String>): File {
        val file = File.createTempFile("holos-$prefix-", ".epub")
        ZipOutputStream(file.outputStream()).use { zos ->
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zos.write(mime)
            zos.closeEntry()
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return file
    }
}
