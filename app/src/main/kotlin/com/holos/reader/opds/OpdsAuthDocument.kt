package com.holos.reader.opds

import com.holos.reader.util.BoundedJson

/**
 * Subset of Authentication for OPDS 1.0 (`application/opds-authentication+json`).
 * Keeps auth metadata bounded and never echoes credentials.
 */
internal data class OpdsAuthDocument(
    val title: String,
    val description: String?,
    val supportsBasic: Boolean,
    val unsupportedFlows: List<String>,
) {
    companion object {
        const val MIME = "application/opds-authentication+json"
        private const val BASIC_FLOW = "http://opds-spec.org/auth/basic"

        fun parse(text: String): OpdsAuthDocument? = runCatching {
            val root = BoundedJson(text).read()
            val title = (root["title"] as? String)?.trim().orEmpty()
            val description = (root["description"] as? String)?.trim()?.takeIf(String::isNotBlank)
            val flows = (root["authentication"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
            if (title.isBlank() && flows.isEmpty()) return null
            val types = flows.mapNotNull { (it["type"] as? String)?.trim()?.takeIf(String::isNotBlank) }
            val supportsBasic = types.any { it.equals(BASIC_FLOW, ignoreCase = true) }
            val unsupported = types.filterNot { it.equals(BASIC_FLOW, ignoreCase = true) }.distinct()
            OpdsAuthDocument(title, description, supportsBasic, unsupported)
        }.getOrNull()
    }
}
