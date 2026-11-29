package com.holos.reader.opds

import java.math.BigDecimal

/** Small, bounded JSON reader shared by the OPDS parser on Android and the JVM.
 * No permissive JavaScript syntax, duplicate keys, or platform org.json stubs.
 */
internal class OpdsJson(private val text: String) {
    private var offset = 0
    private var values = 0

    fun read(): Map<String, Any?> {
        val value = value(0)
        whitespace()
        require(offset == text.length) { "Trailing OPDS JSON content" }
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?> ?: throw IllegalArgumentException("Expected an OPDS JSON object")
    }

    private fun value(depth: Int): Any? {
        require(depth <= 32 && ++values <= 20_000) { "OPDS JSON exceeds structural limits" }
        whitespace()
        return when (peek()) {
            '{' -> {
                offset++
                val result = linkedMapOf<String, Any?>()
                whitespace()
                if (!take('}')) {
                    do {
                        whitespace()
                        val key = string()
                        require(!result.containsKey(key)) { "Duplicate OPDS JSON property" }
                        whitespace()
                        require(take(':')) { "Expected a JSON property value" }
                        result[key] = value(depth + 1)
                        whitespace()
                    } while (take(','))
                    require(take('}')) { "Unclosed OPDS JSON object" }
                }
                result
            }
            '[' -> {
                offset++
                val result = mutableListOf<Any?>()
                whitespace()
                if (!take(']')) {
                    do {
                        result += value(depth + 1)
                        whitespace()
                    } while (take(','))
                    require(take(']')) { "Unclosed OPDS JSON array" }
                }
                result
            }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            '-', in '0'..'9' -> number()
            else -> throw IllegalArgumentException("Invalid OPDS JSON value")
        }
    }

    private fun string(): String {
        require(take('"')) { "Expected a JSON string" }
        val result = StringBuilder()
        while (offset < text.length) {
            when (val char = text[offset++]) {
                '"' -> {
                    val decoded = result.toString()
                    var i = 0
                    while (i < decoded.length) {
                        val c = decoded[i++]
                        if (c.isHighSurrogate()) {
                            require(i < decoded.length && decoded[i++].isLowSurrogate()) { "Invalid JSON Unicode pair" }
                        } else require(!c.isLowSurrogate()) { "Invalid JSON Unicode pair" }
                    }
                    return decoded
                }
                '\\' -> {
                    require(offset < text.length) { "Truncated JSON escape" }
                    result.append(when (val escape = text[offset++]) {
                        '"', '\\', '/' -> escape
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            require(offset + 4 <= text.length) { "Truncated JSON Unicode escape" }
                            require(text.substring(offset, offset + 4).all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) { "Invalid JSON Unicode escape" }
                            val code = text.substring(offset, offset + 4).toIntOrNull(16)
                                ?: throw IllegalArgumentException("Invalid JSON Unicode escape")
                            offset += 4
                            code.toChar()
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape")
                    })
                }
                else -> {
                    require(char >= ' ') { "Unescaped control character in JSON" }
                    result.append(char)
                }
            }
        }
        throw IllegalArgumentException("Unclosed OPDS JSON string")
    }

    private fun number(): BigDecimal {
        val start = offset
        take('-')
        if (!take('0')) {
            require(peek() in '1'..'9') { "Invalid JSON number" }
            while (peek() in '0'..'9') offset++
        }
        if (take('.')) {
            require(peek() in '0'..'9') { "Invalid JSON fraction" }
            while (peek() in '0'..'9') offset++
        }
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            require(peek() in '0'..'9') { "Invalid JSON exponent" }
            while (peek() in '0'..'9') offset++
        }
        require(offset - start <= 128) { "OPDS JSON number is too long" }
        return text.substring(start, offset).toBigDecimal()
    }

    private fun literal(token: String, result: Any?): Any? {
        require(text.startsWith(token, offset)) { "Invalid JSON literal" }
        offset += token.length
        return result
    }

    private fun whitespace() {
        while (offset < text.length && text[offset] in " \t\r\n") offset++
    }

    private fun peek(): Char = text.getOrNull(offset) ?: '\u0000'
    private fun take(char: Char): Boolean = if (peek() == char) { offset++; true } else false
}
