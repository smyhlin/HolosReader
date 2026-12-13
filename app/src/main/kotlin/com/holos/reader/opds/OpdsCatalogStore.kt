package com.holos.reader.opds

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.holos.reader.epub.BookRecord
import com.holos.reader.util.BoundedJson
import java.math.BigDecimal
import java.net.URI
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class OpdsSavedCatalog(
    val id: String,
    val name: String,
    val url: String,
    val username: String = "",
    val encryptedPassword: String? = null,
    val saveCredentials: Boolean = false,
    val lastOpenedAtMs: Long = 0L,
) {
    val hasSavedPassword: Boolean get() = saveCredentials && !encryptedPassword.isNullOrBlank()
}

internal interface OpdsPrefsBackend {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getStringSet(key: String): Set<String>
    fun remove(key: String)
}

internal class SharedPrefsOpdsBackend(private val prefs: SharedPreferences) : OpdsPrefsBackend {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun getStringSet(key: String): Set<String> = prefs.getStringSet(key, emptySet()).orEmpty()
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

internal interface OpdsCredentialCipher {
    fun encrypt(plaintext: String): String?
    fun decrypt(ciphertext: String): String?
}

internal class AndroidKeystoreCredentialCipher(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : OpdsCredentialCipher {
    override fun encrypt(plaintext: String): String? = runCatching {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        "${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
    }.getOrNull()

    override fun decrypt(ciphertext: String): String? = runCatching {
        val sep = ciphertext.indexOf(':')
        if (sep <= 0 || sep >= ciphertext.lastIndex) return null
        val decoder = Base64.getDecoder()
        val iv = decoder.decode(ciphertext.substring(0, sep))
        val encrypted = decoder.decode(ciphertext.substring(sep + 1))
        val key = getExistingKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        const val DEFAULT_KEY_ALIAS = "holos_opds_credentials_v1"
    }
}

internal class OpdsCredentialSaveException : IllegalStateException("Could not save encrypted OPDS credentials")

internal fun sameOpdsLogin(oldUrl: String, oldUser: String, url: String, user: String): Boolean =
    oldUser == user && runCatching { isSameOrigin(URI(oldUrl), URI(url)) }.getOrDefault(false)

/**
 * Computes the storage key for an OPDS acquisition. Digest-pinned HolosReaderServer editions are
 * keyed by catalog, account, acquisition URL, stable entry ID, and digest so metadata-only catalog
 * edits (summary disambiguation, timestamp mtime, title) keep Open available; legacy and
 * third-party links remain sensitive to entry metadata.
 */
internal fun computeOpdsAcquisitionKey(catalogUrl: String, accountName: String, entry: OpdsEntry): String? =
    entry.epub?.let { computeOpdsAcquisitionKey(catalogUrl, accountName, entry, it) }

private fun computeOpdsAcquisitionKey(
    catalogUrl: String,
    accountName: String,
    entry: OpdsEntry,
    acquisition: URI,
): String {
    val parsedCatalog = runCatching { URI(catalogUrl) }.getOrNull()
    val digest = entry.holosEditionDigest(acquisition, parsedCatalog)
    if (digest != null) {
        return hashIdentityFields(
            listOf(
                "holos-edition-v1",
                catalogUrl,
                accountName,
                acquisition.toASCIIString(),
                entry.id.orEmpty(),
                digest,
            ),
        )
    }
    return computeLegacyOpdsAcquisitionKey(catalogUrl, accountName, entry, acquisition)
}

private fun computeLegacyOpdsAcquisitionKey(
    catalogUrl: String,
    accountName: String,
    entry: OpdsEntry,
    acquisition: URI,
): String = hashIdentityFields(
    listOf(
        catalogUrl,
        accountName,
        acquisition.toASCIIString(),
        entry.id.orEmpty(),
        entry.updated.orEmpty(),
        entry.title.trim(),
        entry.summary.orEmpty().trim(),
        entry.epubLength?.toString().orEmpty(),
    ),
)

private fun hashIdentityFields(fields: List<String>): String {
    val identity = fields.joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

private val HOLOS_OPDS_TERMINAL_ROUTE_RE = Regex(
    """/v1/opds(?:/|/catalog(?:\.xml)?|/books/[0-9a-f]{32}/(?:download|cover))?$"""
)

internal fun holosOpdsMountPrefix(url: URI): String? {
    val rawPath = url.rawPath.orEmpty()
    val match = HOLOS_OPDS_TERMINAL_ROUTE_RE.find(rawPath) ?: return ""
    val idx = match.range.first
    if (idx == 0) return ""
    val prefix = rawPath.substring(0, idx)
    return prefix.takeIf(::isValidHolosMountPrefix)
}

private fun isValidHolosMountPrefix(prefix: String): Boolean {
    if (prefix.isEmpty()) return true
    if (!prefix.startsWith('/') || prefix.endsWith('/')) return false
    val segments = prefix.substring(1).split('/')
    return segments.all { seg ->
        seg.isNotEmpty() && seg != "." && seg != ".." &&
            !seg.contains('\\') &&
            !seg.contains("%2f", ignoreCase = true) &&
            !seg.contains("%5c", ignoreCase = true) &&
            seg.none { it.isISOControl() || it.isWhitespace() }
    }
}

internal fun OpdsEntry.holosEditionDigest(acquisition: URI, catalogUrl: URI? = null): String? {
    val bookId = id?.removePrefix("urn:holos:opds:book:") ?: return null
    if (id == bookId || bookId.length != 32 || !bookId.all(::isLowerHex)) return null
    val mountPrefix = if (catalogUrl != null) holosOpdsMountPrefix(catalogUrl) ?: return null else ""
    if (acquisition.rawPath != "$mountPrefix/v1/opds/books/$bookId/download" || acquisition.rawFragment != null) return null
    val query = acquisition.rawQuery ?: return null
    if (query.length != "sha256=".length + 64 || !query.startsWith("sha256=")) return null
    return query.substringAfter('=').takeIf { it.all(::isLowerHex) }
}

internal fun OpdsEntry.selectedHolosEditionDigest(origin: URI, feedSourceUrl: URI? = origin): String? {
    val acquisition = epub ?: return null
    if (feedSourceUrl == null || !isSameOrigin(origin, feedSourceUrl) || !isSameOrigin(origin, acquisition)) return null
    val mountPrefix = holosOpdsMountPrefix(origin) ?: return null
    if (mountPrefix.isNotEmpty()) {
        val feedMount = holosOpdsMountPrefix(feedSourceUrl) ?: return null
        if (feedMount != mountPrefix) return null
        val feedPath = feedSourceUrl.rawPath.orEmpty()
        if (feedPath != "$mountPrefix/v1/opds" && !feedPath.startsWith("$mountPrefix/v1/opds/")) return null
    }
    return holosEditionDigest(acquisition, origin)
}

/**
 * R607: On explicit Refresh of a confirmed Holos OPDS catalog page, drop the pinned `rev`
 * query parameter while preserving `page`, `page_size`, mount path, and other query params
 * so newly added items appear. Unrelated third-party feeds and non-Holos routes are returned
 * unchanged.
 */
internal fun resolveHolosRefreshUrl(clientOrigin: URI, pageUrl: URI, feed: OpdsFeed): URI {
    if (!isSameOrigin(clientOrigin, pageUrl)) return pageUrl
    val mountPrefix = holosOpdsMountPrefix(clientOrigin) ?: return pageUrl
    val holosPaths = setOf(
        "$mountPrefix/v1/opds",
        "$mountPrefix/v1/opds/",
        "$mountPrefix/v1/opds/catalog",
        "$mountPrefix/v1/opds/catalog.xml",
    )
    if (pageUrl.rawPath !in holosPaths) return pageUrl
    val hasHolosEntry = feed.entries.any { it.id?.startsWith("urn:holos:opds:book:") == true }
    val hasHolosStart = feed.start != null &&
        isSameOrigin(clientOrigin, feed.start) &&
        feed.start.rawPath in holosPaths &&
        feed.start.rawQuery?.split('&')?.none { it.substringBefore('=') == "rev" } != false
    if (!hasHolosEntry && !hasHolosStart) return pageUrl
    val rawQuery = pageUrl.rawQuery ?: return pageUrl
    val parts = rawQuery.split('&').filter { it.isNotEmpty() }
    val filtered = parts.filterNot { it.substringBefore('=') == "rev" }
    if (filtered.size == parts.size) return pageUrl
    val base = pageUrl.toASCIIString().substringBefore('?').substringBefore('#')
    val nextQuery = filtered.joinToString("&")
    return if (nextQuery.isEmpty()) URI(base) else URI("$base?$nextQuery")
}

private fun isLowerHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f'

internal class OpdsCatalogStore(
    private val backend: OpdsPrefsBackend,
    private val cipher: OpdsCredentialCipher = AndroidKeystoreCredentialCipher(),
) {
    constructor(prefs: SharedPreferences) : this(
        SharedPrefsOpdsBackend(prefs),
        AndroidKeystoreCredentialCipher(),
    )

    fun listCatalogs(): List<OpdsSavedCatalog> {
        val catalogs = loadInternal()
        return catalogs.sortedWith(
            compareByDescending<OpdsSavedCatalog> { it.lastOpenedAtMs }
                .thenBy { it.name.lowercase() }
                .thenBy { it.url.lowercase() },
        )
    }

    fun findById(id: String): OpdsSavedCatalog? = loadInternal().firstOrNull { it.id == id }

    fun findByUrl(url: String): OpdsSavedCatalog? {
        val normalized = url.trim()
        return loadInternal().firstOrNull { it.url.equals(normalized, ignoreCase = false) }
    }

    fun saveCatalog(
        id: String? = null,
        name: String,
        url: String,
        username: String = "",
        password: String? = null,
        saveCredentials: Boolean = false,
        preserveExistingPasswordIfBlank: Boolean = true,
        lastOpenedAtMs: Long = System.currentTimeMillis(),
    ): OpdsSavedCatalog {
        val trimmedUrl = url.trim()
        val trimmedUser = username.trim()
        val resolvedName = name.trim().ifBlank { defaultCatalogName(trimmedUrl) }
        val existingList = loadInternal().toMutableList()
        val matchIndex = existingList.indexOfFirst {
            (id != null && it.id == id) || (id == null && it.url == trimmedUrl)
        }
        val previous = if (matchIndex >= 0) existingList[matchIndex] else null
        val nextEncryptedPassword: String? = when {
            !saveCredentials -> null
            !password.isNullOrEmpty() -> cipher.encrypt(password) ?: throw OpdsCredentialSaveException()
            preserveExistingPasswordIfBlank && previous != null && previous.saveCredentials &&
                sameOpdsLogin(previous.url, previous.username, trimmedUrl, trimmedUser) -> previous.encryptedPassword
            else -> null
        }
        val updated = OpdsSavedCatalog(
            id = previous?.id ?: id ?: UUID.randomUUID().toString(),
            name = resolvedName,
            url = trimmedUrl,
            username = if (saveCredentials) trimmedUser else "",
            encryptedPassword = nextEncryptedPassword,
            saveCredentials = saveCredentials,
            lastOpenedAtMs = lastOpenedAtMs,
        )
        if (matchIndex >= 0) {
            existingList[matchIndex] = updated
        } else {
            existingList.add(updated)
        }
        persistInternal(existingList)
        return updated
    }

    fun markOpened(id: String, nowMs: Long = System.currentTimeMillis()) {
        val list = loadInternal().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        list[idx] = list[idx].copy(lastOpenedAtMs = nowMs)
        persistInternal(list)
    }

    fun updateCredentials(
        id: String,
        username: String,
        password: String?,
        saveCredentials: Boolean,
    ): OpdsSavedCatalog? {
        val list = loadInternal().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val prev = list[idx]
        val nextEncrypted = when {
            !saveCredentials -> null
            !password.isNullOrEmpty() -> cipher.encrypt(password) ?: throw OpdsCredentialSaveException()
            prev.saveCredentials && prev.username == username.trim() -> prev.encryptedPassword
            else -> null
        }
        val updated = prev.copy(
            username = if (saveCredentials) username.trim() else "",
            encryptedPassword = nextEncrypted,
            saveCredentials = saveCredentials,
        )
        list[idx] = updated
        persistInternal(list)
        return updated
    }

    fun deleteCatalog(id: String): Boolean {
        val list = loadInternal().toMutableList()
        val removed = list.removeAll { it.id == id }
        if (removed) persistInternal(list)
        return removed
    }

    fun decryptPassword(catalog: OpdsSavedCatalog): String {
        if (!catalog.saveCredentials) return ""
        val encrypted = catalog.encryptedPassword?.takeIf { it.isNotBlank() } ?: return ""
        return cipher.decrypt(encrypted).orEmpty()
    }

    fun downloadedBookId(key: String): String? = downloadHistory()[key]

    fun rememberDownload(key: String, bookId: String) = synchronized(downloadHistoryLock) {
        val history = downloadHistory().toMutableMap()
        history.remove(key)
        history[key] = bookId
        persistDownloadHistory(history)
    }

    fun findDownloadedBook(
        catalogUrl: URI,
        accountName: String,
        feedUrl: URI?,
        entry: OpdsEntry,
        findAvailableBook: (String) -> BookRecord?,
    ): BookRecord? {
        val acquisition = entry.epub ?: return null
        val catalogKey = catalogUrl.toASCIIString()
        val key = computeOpdsAcquisitionKey(catalogKey, accountName, entry, acquisition)
        val rawDigest = entry.holosEditionDigest(acquisition, catalogUrl)
        if (rawDigest == null) return downloadedBookId(key)?.let(findAvailableBook)
        // `rel=self` is feed-supplied. Only trust the URL the client actually fetched and its mount prefix.
        val digest = entry.selectedHolosEditionDigest(catalogUrl, feedUrl) ?: return null

        return synchronized(downloadHistoryLock) {
            val history = downloadHistory()
            val exact = history[key]?.let(findAvailableBook)
            if (digest.equals(exact?.contentSha256, ignoreCase = true)) return@synchronized exact

            // Recover pre-#481 metadata-bound pinned keys and pre-#476 legacy unpinned keys within
            // the same catalog/account scope when the local EPUB digest still matches.
            val legacyUrl = URI(acquisition.toASCIIString().substringBefore('?'))
            val fallbackKeys = listOf(
                computeLegacyOpdsAcquisitionKey(catalogKey, accountName, entry, acquisition),
                computeLegacyOpdsAcquisitionKey(catalogKey, accountName, entry, legacyUrl),
            )
            var matchedKey: String? = null
            var matchedBook: BookRecord? = null
            for (candidateKey in fallbackKeys) {
                val bookId = history[candidateKey] ?: continue
                val book = findAvailableBook(bookId) ?: continue
                if (digest.equals(book.contentSha256, ignoreCase = true)) {
                    matchedKey = candidateKey
                    matchedBook = book
                    break
                }
            }
            val legacyBook = matchedBook ?: return@synchronized null
            val legacyKey = checkNotNull(matchedKey)

            val updated = history.toMutableMap()
            updated.remove(legacyKey)
            updated[legacyKey] = legacyBook.id // Keep the prior key even if the history is full.
            updated.remove(key)
            updated[key] = legacyBook.id
            persistDownloadHistory(updated)
            legacyBook
        }
    }

    // An opaque legacy key cannot prove scope after metadata changes. Only the explicit local
    // reuse action may create this association without a matching scoped history key.
    fun reuseLocalEdition(
        catalogUrl: URI,
        accountName: String,
        feedUrl: URI?,
        entry: OpdsEntry,
        book: BookRecord,
        isAvailable: (BookRecord) -> Boolean,
    ): BookRecord? {
        val digest = entry.selectedHolosEditionDigest(catalogUrl, feedUrl) ?: return null
        if (!digest.equals(book.contentSha256, ignoreCase = true) || !isAvailable(book)) return null
        val key = computeOpdsAcquisitionKey(catalogUrl.toASCIIString(), accountName, entry) ?: return null
        rememberDownload(key, book.id)
        return book
    }

    private fun persistDownloadHistory(history: Map<String, String>) {
        val encoded = history.asSequence().drop((history.size - 512).coerceAtLeast(0)).joinToString(",", "{", "}") {
            jsonString(it.key) + ":" + jsonString(it.value)
        }
        backend.putString(KEY_DOWNLOAD_HISTORY, encoded)
    }

    private fun downloadHistory(): Map<String, String> = runCatching {
        val raw = backend.getString(KEY_DOWNLOAD_HISTORY) ?: return emptyMap()
        val parsed = BoundedJson(raw).read() as? Map<*, *> ?: return emptyMap()
        parsed.entries.mapNotNull { (key, id) ->
            if (key is String && id is String) key to id else null
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun loadInternal(): List<OpdsSavedCatalog> {
        val raw = backend.getString(KEY_CATALOGS_V1)
        if (raw != null) {
            return parseCatalogsJson(raw)
        }
        // Seamless one-time migration from legacy single/set "urls" key
        val legacyUrls = backend.getStringSet(KEY_LEGACY_URLS)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .sorted()
        if (legacyUrls.isEmpty()) return emptyList()
        val migrated = legacyUrls.mapIndexed { idx, url ->
            OpdsSavedCatalog(
                id = "legacy_$idx",
                name = defaultCatalogName(url),
                url = url,
                username = "",
                encryptedPassword = null,
                saveCredentials = false,
                lastOpenedAtMs = 0L,
            )
        }
        persistInternal(migrated)
        backend.remove(KEY_LEGACY_URLS)
        return migrated
    }

    private fun persistInternal(catalogs: List<OpdsSavedCatalog>) {
        backend.putString(KEY_CATALOGS_V1, serializeCatalogsJson(catalogs))
    }

    companion object {
        const val PREFS_NAME = "opds_catalogs"
        const val KEY_CATALOGS_V1 = "catalogs_v1"
        private const val KEY_DOWNLOAD_HISTORY = "acquisitions_v1"
        private val downloadHistoryLock = Any()
        const val KEY_LEGACY_URLS = "urls"

        fun defaultCatalogName(url: String): String = try {
            val uri = URI(url.trim())
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return url.trim()
            val pathSegment = uri.path?.trim('/')?.substringBefore('/')?.takeIf { it.isNotBlank() }
            if (pathSegment != null && !pathSegment.equals("opds", ignoreCase = true)) {
                "$host/$pathSegment"
            } else {
                host
            }
        } catch (_: Exception) {
            url.trim()
        }

        internal fun serializeCatalogsJson(catalogs: List<OpdsSavedCatalog>): String = buildString {
            append("{\"version\":1,\"catalogs\":[")
            catalogs.forEachIndexed { index, item ->
                if (index > 0) append(',')
                append('{')
                append("\"id\":").append(jsonString(item.id))
                append(",\"name\":").append(jsonString(item.name))
                append(",\"url\":").append(jsonString(item.url))
                append(",\"username\":").append(jsonString(item.username))
                if (item.encryptedPassword != null && item.saveCredentials) {
                    append(",\"encryptedPassword\":").append(jsonString(item.encryptedPassword))
                } else {
                    append(",\"encryptedPassword\":null")
                }
                append(",\"saveCredentials\":").append(if (item.saveCredentials) "true" else "false")
                append(",\"lastOpenedAtMs\":").append(item.lastOpenedAtMs)
                append('}')
            }
            append("]}")
        }

        internal fun parseCatalogsJson(raw: String): List<OpdsSavedCatalog> = runCatching {
            val root = BoundedJson(raw).read()
            val items = (root["catalogs"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
            items.mapNotNull { obj ->
                val id = (obj["id"] as? String)?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = (obj["url"] as? String)?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = (obj["name"] as? String)?.trim()?.takeIf { it.isNotBlank() } ?: defaultCatalogName(url)
                val username = (obj["username"] as? String).orEmpty()
                val saveCredentials = obj["saveCredentials"] == true
                val encryptedPassword = if (saveCredentials) {
                    (obj["encryptedPassword"] as? String)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val lastOpenedAtMs = when (val ts = obj["lastOpenedAtMs"]) {
                    is BigDecimal -> runCatching { ts.longValueExact() }.getOrDefault(0L)
                    is Number -> ts.toLong()
                    else -> 0L
                }
                OpdsSavedCatalog(
                    id = id,
                    name = name,
                    url = url,
                    username = username,
                    encryptedPassword = encryptedPassword,
                    saveCredentials = saveCredentials,
                    lastOpenedAtMs = lastOpenedAtMs,
                )
            }
        }.getOrDefault(emptyList())

        private fun jsonString(value: String): String = buildString(value.length + 2) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            append("\\u")
                            append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            append(ch)
                        }
                    }
                }
            }
            append('"')
        }
    }
}
