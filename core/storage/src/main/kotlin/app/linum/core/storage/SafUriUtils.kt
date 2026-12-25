package app.linum.core.storage

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure JVM helpers for SAF URI inspection (tree dependency matching and fallback leaf names),
 * enabling deterministic JVM unit tests without Robolectric.
 */
object SafUriUtils {
    private const val TREE_SEGMENT = "/tree/"
    private const val DOCUMENT_SEGMENT = "/document/"

    /**
     * Returns `true` if [documentUriString] is a tree-scoped SAF URI anchored under [treeUriString]
     * (same authority and matching tree identifier segment).
     */
    fun isDocumentUriUnderTree(documentUriString: String, treeUriString: String): Boolean {
        val docUri = runCatching { URI.create(documentUriString) }.getOrNull() ?: return false
        val treeUri = runCatching { URI.create(treeUriString) }.getOrNull() ?: return false
        if (!docUri.scheme.equals("content", ignoreCase = true) ||
            !treeUri.scheme.equals("content", ignoreCase = true)
        ) {
            return false
        }
        if (docUri.authority != treeUri.authority) return false

        val docTreeSegment = extractEncodedTreeSegment(docUri.rawPath.orEmpty()) ?: return false
        val targetTreeSegment = extractEncodedTreeSegment(treeUri.rawPath.orEmpty()) ?: return false
        return docTreeSegment == targetTreeSegment
    }

    /**
     * Extracts a clean human-readable leaf name from a SAF document/tree ID (e.g.
     * `"primary:Documents/Notes"` -> `"Notes"`).
     */
    fun leafNameFromDocumentId(documentId: String): String? {
        val decoded = runCatching {
            URLDecoder.decode(documentId, StandardCharsets.UTF_8.name())
        }.getOrDefault(documentId)
        val afterColon = decoded.substringAfterLast(':')
        val leaf = afterColon.trimEnd('/').substringAfterLast('/')
        return leaf.takeIf { it.isNotBlank() }
    }

    private fun extractEncodedTreeSegment(rawPath: String): String? {
        val startIdx = rawPath.indexOf(TREE_SEGMENT)
        if (startIdx < 0) return null
        val afterTree = rawPath.substring(startIdx + TREE_SEGMENT.length)
        val docIdx = afterTree.indexOf(DOCUMENT_SEGMENT)
        val segment = if (docIdx >= 0) afterTree.substring(0, docIdx) else afterTree.trimEnd('/')
        return segment.takeIf { it.isNotBlank() }
    }
}
