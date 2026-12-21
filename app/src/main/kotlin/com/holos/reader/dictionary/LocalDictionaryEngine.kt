package com.holos.reader.dictionary

import android.content.Context
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Local-first offline dictionary and bilingual translation engine (#194).
 *
 * Supports:
 * - Built-in licensed `.hdict` packs (CC0 starter Ukrainian-English and English-Ukrainian packs).
 * - User-imported StarDict packs (`.ifo` + `.idx` + `.dict` or `.dict.dz`) from local storage.
 * - Ukrainian apostrophe normalization, combining acute stress mark stripping, and inflection-to-lemma
 *   candidate generation with explicit ambiguous-lemma alternatives.
 * - Zero network calls and zero logging of queried words or private book passages.
 */
data class DictionaryPackMetadata(
    val id: String,
    val name: String,
    val sourceLang: String,
    val targetLang: String,
    val license: String,
    val attribution: String,
    val version: String,
    val format: String, // "hdict" or "stardict"
    val entryCount: Int,
) {
    fun languageDirectionLabel(): String = "${sourceLang.lowercase(Locale.ROOT)} → ${targetLang.lowercase(Locale.ROOT)}"
}

data class DictionaryEntry(
    val headword: String,
    val stressedHeadword: String,
    val lemma: String,
    val partOfSpeech: String,
    val definition: String,
    val translation: String,
    val example: String,
    val sourceLang: String,
    val targetLang: String,
    val packId: String,
    val packName: String,
    val packLicense: String,
    val matchKind: UkrainianMorphology.MatchKind = UkrainianMorphology.MatchKind.EXACT,
)

enum class DictionaryLookupStatus {
    FOUND,
    AMBIGUOUS,
    NOT_FOUND,
    MISSING_DICTIONARY,
}

data class DictionaryLookupRequest(
    val selectedText: String,
    val sourceLang: String = "auto",
    val targetLang: String = "en",
    val preferBilingual: Boolean = true,
)

data class DictionaryLookupResult(
    val query: String,
    val normalizedQuery: String,
    val resolvedSourceLang: String,
    val targetLang: String,
    val status: DictionaryLookupStatus,
    val entries: List<DictionaryEntry>,
    val alternatives: List<String>,
    val missingPackMessage: String? = null,
    val isOfflineLocal: Boolean = true,
    val truncated: Boolean = false,
    val totalMatches: Int? = null,
    val returnedMatches: Int = entries.size,
    val nextOffset: Int = returnedMatches,
)

interface DictionaryPackSource {
    val metadata: DictionaryPackMetadata
    fun lookupExact(normalizedHeadword: String): List<DictionaryEntry>
}

/**
 * Pure-Kotlin structured `.hdict` (TSV with `# key: value` headers) dictionary pack.
 */
class HdictPack private constructor(
    override val metadata: DictionaryPackMetadata,
    private val index: Map<String, List<DictionaryEntry>>,
) : DictionaryPackSource {

    override fun lookupExact(normalizedHeadword: String): List<DictionaryEntry> =
        index[normalizedHeadword].orEmpty()

    companion object {
        fun parse(input: InputStream, fallbackId: String = "local-hdict"): HdictPack {
            val headers = HashMap<String, String>()
            val rows = ArrayList<Array<String>>()
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
                var firstLine = true
                while (true) {
                    var line = reader.readLine() ?: break
                    if (firstLine) {
                        firstLine = false
                        if (line.startsWith("\uFEFF")) line = line.substring(1)
                    }
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("#")) {
                        val colon = trimmed.indexOf(':')
                        if (colon > 1) {
                            val k = trimmed.substring(1, colon).trim().lowercase(Locale.ROOT)
                            val v = trimmed.substring(colon + 1).trim()
                            headers[k] = v
                        }
                        continue
                    }
                    val cols = line.split('\t')
                    if (cols.size >= 4) {
                        rows.add(cols.toTypedArray())
                    }
                }
            }

            val id = headers["id"].orEmpty().ifBlank { fallbackId }
            val name = headers["name"].orEmpty().ifBlank { id }
            val sourceLang = headers["source_lang"].orEmpty().ifBlank { "uk" }.lowercase(Locale.ROOT)
            val targetLang = headers["target_lang"].orEmpty().ifBlank { "en" }.lowercase(Locale.ROOT)
            val license = headers["license"].orEmpty().ifBlank { "User-provided local dictionary" }
            val attribution = headers["attribution"].orEmpty()
            val version = headers["version"].orEmpty().ifBlank { "1.0" }

            val map = LinkedHashMap<String, MutableList<DictionaryEntry>>()
            for (cols in rows) {
                val rawLemma = cols[0].trim()
                val stressed = cols.getOrNull(1)?.trim().orEmpty().ifBlank { rawLemma }
                val pos = cols.getOrNull(2)?.trim().orEmpty()
                val def = cols.getOrNull(3)?.trim().orEmpty()
                val trans = cols.getOrNull(4)?.trim().orEmpty()
                val ex = cols.getOrNull(5)?.trim().orEmpty()
                val normKey = UkrainianMorphology.normalizeForLookup(rawLemma)
                if (normKey.isEmpty()) continue
                val entry = DictionaryEntry(
                    headword = rawLemma,
                    stressedHeadword = stressed,
                    lemma = normKey,
                    partOfSpeech = pos,
                    definition = def,
                    translation = trans,
                    example = ex,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    packId = id,
                    packName = name,
                    packLicense = license,
                )
                map.getOrPut(normKey) { ArrayList() }.add(entry)
            }

            val meta = DictionaryPackMetadata(
                id = id,
                name = name,
                sourceLang = sourceLang,
                targetLang = targetLang,
                license = license,
                attribution = attribution,
                version = version,
                format = "hdict",
                entryCount = rows.size,
            )
            return HdictPack(meta, map)
        }
    }
}

/**
 * Pure-Kotlin StarDict (`.ifo` + `.idx` + `.dict` or gzipped `.dict.dz`) local dictionary pack reader.
 * Supports 32-bit and 64-bit index offsets and standard text/HTML/XDXF `sametypesequence` payloads.
 */
class StarDictPack private constructor(
    override val metadata: DictionaryPackMetadata,
    private val index: Map<String, List<IndexRecord>>,
    private val dictBytes: ByteArray,
    private val sameTypeSequence: String,
) : DictionaryPackSource {

    private data class IndexRecord(
        val rawWord: String,
        val offset: Int,
        val size: Int,
    )

    override fun lookupExact(normalizedHeadword: String): List<DictionaryEntry> {
        val recs = index[normalizedHeadword] ?: return emptyList()
        val out = ArrayList<DictionaryEntry>(recs.size)
        for (rec in recs) {
            if (rec.offset < 0 || rec.size <= 0 || rec.offset + rec.size > dictBytes.size) continue
            val rawText = decodeRecord(dictBytes, rec.offset, rec.size, sameTypeSequence)
            if (rawText.isEmpty()) continue
            out.add(
                DictionaryEntry(
                    headword = rec.rawWord,
                    stressedHeadword = rec.rawWord,
                    lemma = normalizedHeadword,
                    partOfSpeech = "",
                    definition = rawText,
                    translation = if (metadata.sourceLang != metadata.targetLang) rawText else "",
                    example = "",
                    sourceLang = metadata.sourceLang,
                    targetLang = metadata.targetLang,
                    packId = metadata.id,
                    packName = metadata.name,
                    packLicense = metadata.license,
                )
            )
        }
        return out
    }

    companion object {
        fun loadFromDirectory(dir: File): List<StarDictPack> {
            if (!dir.exists() || !dir.isDirectory) return emptyList()
            val ifoFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".ifo", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?: return emptyList()
            val packs = ArrayList<StarDictPack>()
            for (ifo in ifoFiles) {
                val base = ifo.name.substringBeforeLast('.')
                val idx = File(dir, "$base.idx")
                val dict = File(dir, "$base.dict").takeIf { it.exists() }
                    ?: File(dir, "$base.dict.dz").takeIf { it.exists() }
                if (!idx.exists() || dict == null) continue
                runCatching {
                    val dictStream: InputStream = if (dict.name.endsWith(".dz", ignoreCase = true)) {
                        GZIPInputStream(FileInputStream(dict))
                    } else {
                        FileInputStream(dict)
                    }
                    FileInputStream(ifo).use { ifoIn ->
                        FileInputStream(idx).use { idxIn ->
                            dictStream.use { dIn ->
                                packs.add(parse(ifoIn, idxIn, dIn, fallbackId = "stardict-$base"))
                            }
                        }
                    }
                }
            }
            return packs
        }

        fun parse(
            ifoInput: InputStream,
            idxInput: InputStream,
            dictInput: InputStream,
            fallbackId: String = "stardict-local",
            sourceLangOverride: String? = null,
            targetLangOverride: String? = null,
        ): StarDictPack {
            val props = HashMap<String, String>()
            BufferedReader(InputStreamReader(ifoInput, StandardCharsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        props[line.substring(0, eq).trim().lowercase(Locale.ROOT)] =
                            line.substring(eq + 1).trim()
                    }
                }
            }
            val bookName = props["bookname"].orEmpty().ifBlank { fallbackId }
            val offsetBits = props["idxoffsetbits"]?.toIntOrNull() ?: 32
            val sameType = props["sametypesequence"].orEmpty().trim()
            val srcLang = (sourceLangOverride ?: props["sourcelang"] ?: inferLangPair(bookName).first).lowercase(Locale.ROOT)
            val tgtLang = (targetLangOverride ?: props["targetlang"] ?: inferLangPair(bookName).second).lowercase(Locale.ROOT)
            val license = props["license"] ?: props["description"] ?: "User-imported StarDict dictionary"
            val author = props["author"].orEmpty()
            val version = props["version"].orEmpty().ifBlank { "2.4.2" }

            val idxBytes = readAllBounded(idxInput, maxBytes = 64 * 1024 * 1024)
            val dictBytes = readAllBounded(dictInput, maxBytes = 128 * 1024 * 1024)

            val map = LinkedHashMap<String, MutableList<IndexRecord>>()
            val dis = DataInputStream(ByteArrayInputStream(idxBytes))
            var count = 0
            val wordBuf = ByteArrayOutputStream(64)
            while (dis.available() > 0) {
                wordBuf.reset()
                var b = dis.read()
                while (b > 0) {
                    wordBuf.write(b)
                    b = dis.read()
                }
                if (b < 0) break
                val rawWord = wordBuf.toString(StandardCharsets.UTF_8.name())
                val offset = if (offsetBits == 64) {
                    dis.readLong().toInt()
                } else {
                    dis.readInt()
                }
                val size = dis.readInt()
                val norm = UkrainianMorphology.normalizeForLookup(rawWord)
                if (norm.isNotEmpty() && offset >= 0 && size > 0) {
                    map.getOrPut(norm) { ArrayList() }.add(IndexRecord(rawWord, offset, size))
                    count++
                }
            }

            val meta = DictionaryPackMetadata(
                id = fallbackId,
                name = bookName,
                sourceLang = srcLang,
                targetLang = tgtLang,
                license = license,
                attribution = author,
                version = version,
                format = "stardict",
                entryCount = count,
            )
            return StarDictPack(meta, map, dictBytes, sameType)
        }

        internal fun decodeRecord(
            bytes: ByteArray,
            offset: Int,
            size: Int,
            sameTypeSequence: String,
        ): String {
            val end = (offset + size).coerceAtMost(bytes.size)
            var pos = offset
            val meanings = ArrayList<String>()

            fun readBigEndianInt(at: Int): Int {
                return ((bytes[at].toInt() and 0xFF) shl 24) or
                    ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[at + 2].toInt() and 0xFF) shl 8) or
                    (bytes[at + 3].toInt() and 0xFF)
            }

            fun handleField(type: Char, fieldStart: Int, fieldEnd: Int) {
                if (fieldEnd <= fieldStart) return
                // Trim any trailing NUL bytes within field bounds
                var cleanEnd = fieldEnd
                while (cleanEnd > fieldStart && bytes[cleanEnd - 1] == 0.toByte()) cleanEnd--
                if (cleanEnd <= fieldStart) return
                when (type) {
                    // Phonetic / resource / binary fields are not definitions/translations
                    't', 'y', 'r' -> return
                    // Plain text fields: keep angle brackets intact (R817)
                    'm', 'l', 'g', 'n' -> {
                        val text = String(bytes, fieldStart, cleanEnd - fieldStart, StandardCharsets.UTF_8)
                            .replace("\u0000", "")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        if (text.isNotEmpty()) meanings.add(text)
                    }
                    // Markup fields (HTML / XDXF / KingSoft / MediaWiki)
                    'h', 'x', 'k', 'w' -> {
                        val text = String(bytes, fieldStart, cleanEnd - fieldStart, StandardCharsets.UTF_8)
                            .replace("\u0000", "")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace("&lt;", "<")
                            .replace("&gt;", ">")
                            .replace("&amp;", "&")
                            .replace("&quot;", "\"")
                            .replace("&#39;", "'")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        if (text.isNotEmpty()) meanings.add(text)
                    }
                    else -> return
                }
            }

            if (sameTypeSequence.isNotEmpty()) {
                for (i in sameTypeSequence.indices) {
                    if (pos >= end) break
                    val type = sameTypeSequence[i]
                    val isLast = (i == sameTypeSequence.lastIndex)
                    if (type.isLowerCase()) {
                        if (isLast) {
                            handleField(type, pos, end)
                            pos = end
                        } else {
                            var nul = pos
                            while (nul < end && bytes[nul] != 0.toByte()) nul++
                            handleField(type, pos, nul)
                            pos = if (nul < end) nul + 1 else end
                        }
                    } else {
                        if (isLast) {
                            pos = end
                        } else if (pos + 4 <= end) {
                            val len = readBigEndianInt(pos).coerceAtLeast(0)
                            pos = (pos + 4 + len).coerceAtMost(end)
                        } else {
                            break
                        }
                    }
                }
            } else {
                while (pos < end) {
                    val type = (bytes[pos].toInt() and 0xFF).toChar()
                    pos++
                    if (type.isLowerCase()) {
                        var nul = pos
                        while (nul < end && bytes[nul] != 0.toByte()) nul++
                        handleField(type, pos, nul)
                        pos = if (nul < end) nul + 1 else end
                    } else if (type.isUpperCase()) {
                        if (pos + 4 <= end) {
                            val len = readBigEndianInt(pos).coerceAtLeast(0)
                            pos = (pos + 4 + len).coerceAtMost(end)
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }
            }
            return meanings.joinToString("; ")
        }

        internal fun inferLangPair(bookName: String): Pair<String, String> {
            val normalized = bookName
                .lowercase(Locale.ROOT)
                .replace(Regex("[\u2010\u2011\u2012\u2013\u2014\u2015\u2212\u2192/]+"), "-")
                .replace(Regex("\\s*-\\s*"), "-")
                .replace(Regex("\\s+"), " ")
                .trim()
            return when {
                "en-uk" in normalized || "english-ukrainian" in normalized || "англійсько-українськ" in normalized -> "en" to "uk"
                "uk-en" in normalized || "ukrainian-english" in normalized || "українсько-англійськ" in normalized -> "uk" to "en"
                "uk-uk" in normalized || "ukrainian-ukrainian" in normalized || "тлумачний" in normalized -> "uk" to "uk"
                else -> "uk" to "en"
            }
        }

        private fun readAllBounded(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                require(total <= maxBytes) { "Dictionary file exceeds safety limit ($maxBytes bytes)" }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}

/**
 * Coordinates all installed local offline dictionary packs and resolves Ukrainian/English queries
 * without touching the network or logging user passages.
 */
class LocalDictionaryEngine(
    private val packs: List<DictionaryPackSource>,
) {
    fun listPacks(): List<DictionaryPackMetadata> = packs.map { it.metadata }

    fun supportedLanguagePairs(): List<Pair<String, String>> =
        packs.map { it.metadata.sourceLang to it.metadata.targetLang }.distinct()

    fun lookup(request: DictionaryLookupRequest): DictionaryLookupResult {
        val raw = request.selectedText.trim()
        val norm = UkrainianMorphology.normalizeForLookup(raw)
        val resolvedSource = if (request.sourceLang.equals("auto", ignoreCase = true) || request.sourceLang.isBlank()) {
            UkrainianMorphology.detectLanguage(raw)
        } else {
            request.sourceLang.lowercase(Locale.ROOT)
        }
        val targetLang = request.targetLang.lowercase(Locale.ROOT).ifBlank {
            if (resolvedSource == "uk") "en" else "uk"
        }

        val matchingPacks = selectMatchingPacks(resolvedSource, targetLang, request.preferBilingual)
        if (matchingPacks.isEmpty()) {
            return DictionaryLookupResult(
                query = raw,
                normalizedQuery = norm,
                resolvedSourceLang = resolvedSource,
                targetLang = targetLang,
                status = DictionaryLookupStatus.MISSING_DICTIONARY,
                entries = emptyList(),
                alternatives = emptyList(),
                missingPackMessage = buildMissingPackMessage(resolvedSource, targetLang),
                isOfflineLocal = true,
            )
        }

        if (norm.isEmpty()) {
            return DictionaryLookupResult(
                query = raw,
                normalizedQuery = "",
                resolvedSourceLang = resolvedSource,
                targetLang = targetLang,
                status = DictionaryLookupStatus.NOT_FOUND,
                entries = emptyList(),
                alternatives = emptyList(),
                isOfflineLocal = true,
            )
        }

        val candidates = UkrainianMorphology.candidateLemmas(raw, resolvedSource)
        val matchedEntries = ArrayList<DictionaryEntry>()
        // R445/R565: Use a structured key that includes translation and trimmed example so distinct
        // translations and distinct usage examples survive deduplication while exact duplicates collapse.
        data class EntryDedupKey(
            val packId: String,
            val lemma: String,
            val stressedHeadword: String,
            val partOfSpeech: String,
            val definition: String,
            val translation: String,
            val example: String,
        )
        val seenKeys = HashSet<EntryDedupKey>()

        // R396/R483/R564: Strip surrounding quotes/punctuation while keeping combining acute accent
        // (U+0301) and normalizing canonically equivalent Unicode BEFORE deciding same-language
        // fallback so a conflicting explicit stress in a monolingual pack does not hide a valid
        // stress-matching sense in a compatible bilingual pack.
        val stressedNormalizedInput = UkrainianMorphology.normalizeForStressedComparison(raw)
        val hasExplicitStress = UkrainianMorphology.COMBINING_ACUTE in stressedNormalizedInput

        fun matchesExplicitStress(entry: DictionaryEntry): Boolean =
            UkrainianMorphology.normalizeForStressedComparison(entry.stressedHeadword) == stressedNormalizedInput

        fun collectMatches(
            targetPacks: List<DictionaryPackSource>,
            requireExplicitStress: Boolean = false,
        ) {
            for (cand in candidates) {
                for (pack in targetPacks) {
                    val hits = pack.lookupExact(cand.lemma)
                    for (hit in hits) {
                        if (requireExplicitStress && !matchesExplicitStress(hit)) continue
                        val dedupKey = EntryDedupKey(
                            packId = hit.packId,
                            lemma = hit.lemma,
                            stressedHeadword = hit.stressedHeadword,
                            partOfSpeech = hit.partOfSpeech,
                            definition = hit.definition,
                            translation = hit.translation,
                            example = hit.example.trim(),
                        )
                        if (seenKeys.add(dedupKey)) {
                            matchedEntries.add(hit.copy(matchKind = cand.matchKind))
                        }
                    }
                }
            }
        }

        collectMatches(matchingPacks)
        // R464 / R564: When same-language lookup (e.g. UK -> UK) misses across all exact-direction
        // packs — or when an explicit stress mark has no stress-matching sense in the primary
        // same-language packs — fall back to compatible same-source packs (such as bundled UK -> EN)
        // while keeping each returned entry's own language pair intact.
        if (resolvedSource == targetLang) {
            val primaryMissed = matchedEntries.isEmpty()
            val primaryMissedExplicitStress = !primaryMissed && hasExplicitStress &&
                matchedEntries.none(::matchesExplicitStress)
            if (primaryMissed || primaryMissedExplicitStress) {
                val primarySet = matchingPacks.toHashSet()
                val fallbackPacks = packs.filter { it.metadata.sourceLang == resolvedSource && it !in primarySet }
                if (fallbackPacks.isNotEmpty()) {
                    collectMatches(fallbackPacks, requireExplicitStress = primaryMissedExplicitStress)
                }
            }
        }

        val orderedEntries = if (hasExplicitStress) {
            matchedEntries.sortedByDescending(::matchesExplicitStress)
        } else {
            matchedEntries
        }

        val distinctLemmas = orderedEntries.map { it.lemma }.distinct()
        val distinctAlternatives = orderedEntries.map { entry ->
            if (entry.partOfSpeech.isNotBlank()) {
                "${entry.stressedHeadword} (${entry.partOfSpeech})"
            } else {
                entry.stressedHeadword
            }
        }.distinct()

        val status = when {
            orderedEntries.isEmpty() -> DictionaryLookupStatus.NOT_FOUND
            distinctLemmas.size > 1 || orderedEntries.size > 1 -> DictionaryLookupStatus.AMBIGUOUS
            else -> DictionaryLookupStatus.FOUND
        }

        return DictionaryLookupResult(
            query = raw,
            normalizedQuery = norm,
            resolvedSourceLang = resolvedSource,
            targetLang = targetLang,
            status = status,
            entries = orderedEntries,
            alternatives = distinctAlternatives,
            isOfflineLocal = true,
        )
    }

    private fun selectMatchingPacks(
        sourceLang: String,
        targetLang: String,
        preferBilingual: Boolean,
    ): List<DictionaryPackSource> {
        val exact = packs.filter {
            it.metadata.sourceLang == sourceLang && it.metadata.targetLang == targetLang
        }
        if (exact.isNotEmpty()) return exact

        if (sourceLang == targetLang) {
            val withSourceDefs = packs.filter { it.metadata.sourceLang == sourceLang }
            if (withSourceDefs.isNotEmpty()) return withSourceDefs
        }

        if (!preferBilingual) {
            val sameSource = packs.filter { it.metadata.sourceLang == sourceLang }
            if (sameSource.isNotEmpty()) return sameSource
        }

        return emptyList()
    }

    private fun buildMissingPackMessage(sourceLang: String, targetLang: String): String {
        val dir = "${sourceLang.uppercase(Locale.ROOT)} → ${targetLang.uppercase(Locale.ROOT)}"
        return "No offline dictionary pack installed for $dir. Import a StarDict (.ifo/.idx/.dict) or .hdict pack into local dictionaries to look up words offline."
    }

    companion object {
        private val BUNDLED_ASSETS = listOf(
            "dictionaries/holos_uk_en_cc0.hdict",
            "dictionaries/holos_en_uk_cc0.hdict",
        )

        fun userDictionariesDir(context: Context): File =
            File(context.applicationContext.filesDir, "dictionaries").apply { mkdirs() }

        fun loadDefault(context: Context): LocalDictionaryEngine {
            val appCtx = context.applicationContext
            val loaded = ArrayList<DictionaryPackSource>()

            val userDir = userDictionariesDir(appCtx)
            loaded.addAll(StarDictPack.loadFromDirectory(userDir))
            userDir.listFiles { f -> f.isFile && f.name.endsWith(".hdict", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    runCatching {
                        FileInputStream(file).use { input ->
                            loaded.add(HdictPack.parse(input, fallbackId = "user-${file.nameWithoutExtension}"))
                        }
                    }
                }

            for (assetPath in BUNDLED_ASSETS) {
                runCatching {
                    appCtx.assets.open(assetPath).use { input ->
                        loaded.add(HdictPack.parse(input, fallbackId = assetPath.substringAfterLast('/').substringBeforeLast('.')))
                    }
                }
            }

            return LocalDictionaryEngine(loaded)
        }
    }
}
