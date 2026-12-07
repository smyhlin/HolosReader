package com.holos.reader.epub

import java.security.MessageDigest

/**
 * Pure-JVM EPUB 3.3 §7.4 IDPF and Adobe font deobfuscation helper (#185).
 *
 * Parses `META-INF/encryption.xml` for font obfuscation entries and reverses:
 * - **IDPF** (`http://www.idpf.org/2008/embedding`): SHA-1 of XML-whitespace-stripped
 *   OPF `unique-identifier` XORed over the first 1040 bytes.
 * - **Adobe** (`http://ns.adobe.com/pdf/enc#RC`): 16-byte UUID key derived from OPF
 *   `unique-identifier` XORed over the first 1024 bytes.
 *
 * Validates resulting SFNT/OpenType headers so corrupted or mismatched fonts fall back
 * safely without crashing native font loading.
 */
object EpubFontObfuscation {

    const val ALGO_IDPF = "http://www.idpf.org/2008/embedding"
    const val ALGO_ADOBE = "http://ns.adobe.com/pdf/enc#rc"

    private const val IDPF_PREFIX_BYTES = 1040
    private const val ADOBE_PREFIX_BYTES = 1024

    enum class Algorithm {
        IDPF,
        ADOBE,
    }

    private val RE_XML_COMMENT = Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL))
    private val RE_ENCRYPTED_DATA = Regex(
        "<(?:[a-zA-Z0-9_-]+:)?EncryptedData\\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?EncryptedData>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_ALGO_ATTR = Regex(
        "<(?:[a-zA-Z0-9_-]+:)?EncryptionMethod\\b[^>]*\\bAlgorithm\\s*=\\s*[\"']([^\"']+)[\"']",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val RE_URI_ATTR = Regex(
        "<(?:[a-zA-Z0-9_-]+:)?CipherReference\\b[^>]*\\bURI\\s*=\\s*[\"']([^\"']+)[\"']",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /**
     * Parses `META-INF/encryption.xml` and returns a map of normalized ZIP entry paths
     * (lowercase key -> [Algorithm]) for entries using IDPF or Adobe font obfuscation.
     */
    fun parseObfuscatedFontMap(encryptionXml: String?): Map<String, Algorithm> {
        if (encryptionXml.isNullOrBlank()) return emptyMap()
        val cleaned = RE_XML_COMMENT.replace(encryptionXml, "")
        val out = LinkedHashMap<String, Algorithm>(4)
        for (m in RE_ENCRYPTED_DATA.findAll(cleaned)) {
            val block = m.groupValues[1]
            val algoRaw = RE_ALGO_ATTR.find(block)?.groupValues?.get(1)?.trim()?.lowercase() ?: continue
            val algo = when (algoRaw) {
                ALGO_IDPF -> Algorithm.IDPF
                ALGO_ADOBE -> Algorithm.ADOBE
                else -> continue
            }
            val uriRaw = RE_URI_ATTR.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val normalized = normalizeZipPath(uriRaw)
            if (normalized.isNotEmpty()) {
                out[normalized.lowercase()] = algo
            }
        }
        return out
    }

    /**
     * Computes the 20-byte IDPF obfuscation key per EPUB 3.3 §7.4:
     * strip XML whitespace (U+0020, U+0009, U+000D, U+000A), UTF-8 encode, SHA-1 digest.
     */
    fun computeIdpfKey(uniqueIdentifier: String): ByteArray? {
        val stripped = buildString(uniqueIdentifier.length) {
            for (ch in uniqueIdentifier) {
                if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') append(ch)
            }
        }
        if (stripped.isEmpty()) return null
        return MessageDigest.getInstance("SHA-1").digest(stripped.toByteArray(Charsets.UTF_8))
    }

    /**
     * Computes the 16-byte Adobe obfuscation key from the OPF `unique-identifier` UUID.
     */
    fun computeAdobeKey(uniqueIdentifier: String): ByteArray? {
        val trimmed = uniqueIdentifier.trim().removePrefix("urn:uuid:").removePrefix("URN:UUID:")
        val hex = buildString(32) {
            for (ch in trimmed) {
                if (ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F') append(ch)
            }
        }
        if (hex.length < 32) return null
        val key = ByteArray(16)
        for (i in 0 until 16) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            key[i] = ((hi shl 4) or lo).toByte()
        }
        return key
    }

    /**
     * Deobfuscates (or obfuscates, since XOR is symmetric) font bytes using [algorithm]
     * and [uniqueIdentifier]. Returns `null` if the key cannot be derived.
     */
    fun transformFontBytes(
        bytes: ByteArray,
        algorithm: Algorithm,
        uniqueIdentifier: String?,
    ): ByteArray? {
        if (bytes.isEmpty() || uniqueIdentifier.isNullOrBlank()) return null
        val (key, prefixLen) = when (algorithm) {
            Algorithm.IDPF -> (computeIdpfKey(uniqueIdentifier) ?: return null) to IDPF_PREFIX_BYTES
            Algorithm.ADOBE -> (computeAdobeKey(uniqueIdentifier) ?: return null) to ADOBE_PREFIX_BYTES
        }
        val out = bytes.copyOf()
        val limit = minOf(out.size, prefixLen)
        val keyLen = key.size
        for (i in 0 until limit) {
            out[i] = (out[i].toInt() xor key[i % keyLen].toInt()).toByte()
        }
        return out
    }

    /**
     * Verifies that [bytes] starts with a recognized TrueType / OpenType SFNT signature:
     * - `0x00010000` (TrueType)
     * - `OTTO` (OpenType CFF)
     * - `true` (Apple TrueType)
     * - `ttcf` (TrueType Collection)
     */
    fun isValidSfntHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val isOtto = b0 == 'O'.code && b1 == 'T'.code && b2 == 'T'.code && b3 == 'O'.code
        val isTrue = b0 == 't'.code && b1 == 'r'.code && b2 == 'u'.code && b3 == 'e'.code
        val isTtcf = b0 == 't'.code && b1 == 't'.code && b2 == 'c'.code && b3 == 'f'.code
        return isTtf || isOtto || isTrue || isTtcf
    }

    private fun normalizeZipPath(raw: String): String {
        val decoded = raw.replace("%20", " ").trim().removePrefix("./").removePrefix("/")
        val parts = ArrayList<String>()
        for (seg in decoded.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }
}
