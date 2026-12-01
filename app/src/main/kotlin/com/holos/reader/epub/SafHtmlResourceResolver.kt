package com.holos.reader.epub

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * SAF directory-tree resource resolver for local HTML imports under `ACTION_OPEN_DOCUMENT_TREE` (#202).
 *
 * Resolves relative illustrations and local CSS strictly inside the user-granted [treeUri] / [rootDocId],
 * enforcing bounded byte reads and rejecting traversal above the granted tree root.
 */
internal class SafHtmlResourceResolver(
    private val contentResolver: ContentResolver,
    private val treeUri: Uri,
    private val rootDocId: String,
    private val currentDirSegments: List<String>,
) : HtmlResourceResolver {

    private data class ChildEntry(
        val docId: String,
        val displayName: String,
        val mimeType: String,
        val isDir: Boolean,
    )

    private val dirCache = HashMap<String, List<ChildEntry>>()

    override fun resolveRelative(relativePath: String, maxBytes: Int): HtmlResourceResult {
        val rawCombined = if (currentDirSegments.isEmpty()) {
            relativePath
        } else {
            currentDirSegments.joinToString("/") + "/" + relativePath
        }
        val normalized = HtmlImporter.normalizeRelativeResourcePath(rawCombined)
            ?: return HtmlResourceResult.Rejected(relativePath, "Path escapes granted folder or uses unsafe scheme")

        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            return HtmlResourceResult.Missing(normalized)
        }

        return try {
            var dirDocId = rootDocId
            for (i in 0 until segments.lastIndex) {
                val seg = segments[i]
                val children = listChildren(dirDocId)
                val match = children.firstOrNull { it.isDir && it.displayName == seg }
                    ?: children.firstOrNull { it.isDir && it.displayName.equals(seg, ignoreCase = true) }
                    ?: return HtmlResourceResult.Missing(normalized)
                dirDocId = match.docId
            }

            val leafName = segments.last()
            val leafChildren = listChildren(dirDocId)
            val fileMatch = leafChildren.firstOrNull { !it.isDir && it.displayName == leafName }
                ?: leafChildren.firstOrNull { !it.isDir && it.displayName.equals(leafName, ignoreCase = true) }
                ?: return HtmlResourceResult.Missing(normalized)

            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, fileMatch.docId)
            val bytes = readBounded(docUri, maxBytes)
                ?: return HtmlResourceResult.Unreadable(normalized, "Sibling resource exceeds $maxBytes byte limit or is empty")

            val mime = fileMatch.mimeType
                .takeIf { it.isNotBlank() && it != "application/octet-stream" }
                ?: HtmlImporter.guessMediaTypeFromPath(normalized)

            HtmlResourceResult.Found(
                bytes = bytes,
                mediaType = mime,
                canonicalPath = normalized,
            )
        } catch (e: SecurityException) {
            HtmlResourceResult.Unreadable(normalized, e.message ?: "Permission denied reading sibling resource")
        } catch (e: Exception) {
            HtmlResourceResult.Unreadable(normalized, e.message ?: "Error reading sibling resource")
        }
    }

    private fun listChildren(parentDocId: String): List<ChildEntry> {
        dirCache[parentDocId]?.let { return it }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val out = mutableListOf<ChildEntry>()
        contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val isDir = mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)
                out.add(ChildEntry(docId, name, mime.lowercase(Locale.ROOT), isDir))
            }
        }
        dirCache[parentDocId] = out
        return out
    }

    private fun readBounded(uri: Uri, maxBytes: Int): ByteArray? {
        val stream = contentResolver.openInputStream(uri) ?: return null
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return if (total == 0) null else out.toByteArray()
        }
    }
}
