package app.linum.core.model

/**
 * Recent local document tracked via persistent Android SAF URI.
 */
data class RecentDocument(
    val uriString: String,
    val displayName: String,
    val lastOpenedEpochMillis: Long,
    val lastAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
)

/**
 * User-pinned directory granted via SAF tree permission (no forced vault setup).
 */
data class PinnedFolder(val treeUriString: String, val displayName: String, val pinnedAtEpochMillis: Long)
