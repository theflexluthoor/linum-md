package app.linum.core.model

/**
 * Recent local document tracked via persistent Android SAF URI.
 */
data class RecentDocument(
    val uriString: String,
    val displayName: String,
    val lastOpenedEpochMillis: Long,
    val parentFolderName: String? = null,
    val lastAnchor: ScrollAnchor = ScrollAnchor(lineIndex = 0)
) {
    init {
        require(uriString.isNotBlank()) { "uriString must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(lastOpenedEpochMillis >= 0L) { "lastOpenedEpochMillis must be non-negative" }
    }
}

/**
 * Local folder tracked via SAF tree permission (supports both folder history and pinned favorites,
 * with zero forced vaults).
 */
data class PinnedFolder(
    val treeUriString: String,
    val displayName: String,
    val pinnedAtEpochMillis: Long,
    val lastOpenedEpochMillis: Long = pinnedAtEpochMillis,
    val isPinned: Boolean = true
) {
    init {
        require(treeUriString.isNotBlank()) { "treeUriString must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(pinnedAtEpochMillis >= 0L) { "pinnedAtEpochMillis must be non-negative" }
        require(lastOpenedEpochMillis >= 0L) { "lastOpenedEpochMillis must be non-negative" }
    }
}

/**
 * Single child entry (directory or Markdown document) inside an opened SAF folder.
 */
data class FolderItem(
    val uriString: String,
    val documentId: String,
    val displayName: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedEpochMillis: Long = 0L
) {
    init {
        require(uriString.isNotBlank()) { "uriString must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(sizeBytes >= 0L) { "sizeBytes must not be non-negative" }
        require(lastModifiedEpochMillis >= 0L) { "lastModifiedEpochMillis must be non-negative" }
    }
}

/**
 * Local Markdown document loaded from Android SAF storage.
 */
data class LoadedDocument(
    val uriString: String,
    val displayName: String,
    val content: String,
    val isReadOnly: Boolean = false,
    val hadLossyUtf8: Boolean = false
) {
    init {
        require(uriString.isNotBlank()) { "uriString must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
    }
}

/**
 * Unsaved draft or in-flight edit persisted to the private local crash-recovery journal.
 */
data class RecoverySnapshot(
    val key: String,
    val targetUriString: String?,
    val displayName: String,
    val content: String,
    val updatedAtEpochMillis: Long
) {
    init {
        require(key.matches(RECOVERY_KEY_PATTERN)) { "Invalid recovery key: $key" }
        require(targetUriString == null || targetUriString.isNotBlank()) {
            "targetUriString must be null or non-blank"
        }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(updatedAtEpochMillis >= 0L) { "updatedAtEpochMillis must be non-negative" }
    }

    companion object {
        private val RECOVERY_KEY_PATTERN = Regex("^[a-z0-9_-]{1,80}$")
    }
}

/**
 * Pure filename normalization and validation utilities for local Markdown documents.
 */
object MarkdownFileNames {
    private val MARKDOWN_EXTENSIONS = setOf("md", "markdown", "mdown", "mkd", "mkdn")
    private val FORBIDDEN_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private const val MAX_NAME_LENGTH = 120
    private const val DEFAULT_EXTENSION = ".md"

    /**
     * Returns `true` when [fileName] carries a recognized Markdown extension with a non-empty base.
     */
    fun isMarkdownFileName(fileName: String): Boolean {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return false
        val ext = fileName.substring(dot + 1).lowercase()
        return ext in MARKDOWN_EXTENSIONS
    }

    /**
     * Sanitizes user input into a valid Markdown file name ending with `.md` (preserving
     * an existing recognized Markdown extension) and strictly bounded to [MAX_NAME_LENGTH]
     * UTF-16 code units without splitting surrogate pairs. Returns `null` if no valid base remains.
     */
    fun normalizeOrNull(rawInput: String): String? {
        val stripped = buildString(rawInput.length) {
            for (ch in rawInput.trim()) {
                if (!ch.isISOControl() && ch !in FORBIDDEN_CHARS) {
                    append(ch)
                }
            }
        }.trim()

        // Reject dotfiles like `.md` or `.hidden` that have no base name before leading dots.
        if (stripped.isEmpty() || stripped.startsWith('.')) {
            val withoutLeadingDots = stripped.trimStart('.')
            if (withoutLeadingDots.isEmpty() || withoutLeadingDots.lowercase() in MARKDOWN_EXTENSIONS) {
                return null
            }
        }

        val noLeadingDots = stripped.trimStart('.').trim()
        if (noLeadingDots.isEmpty()) return null

        val (rawBase, extension) = splitBaseAndExtension(noLeadingDots)
        val cleanBase = rawBase.trimEnd('.', ' ').trim()
        if (cleanBase.isEmpty()) return null

        val maxBaseLen = (MAX_NAME_LENGTH - extension.length).coerceAtLeast(1)
        val boundedBase = truncateUtf16Safe(cleanBase, maxBaseLen).trimEnd('.', ' ')
        if (boundedBase.isEmpty()) return null

        return "$boundedBase$extension"
    }

    private fun splitBaseAndExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot > 0 && dot < name.lastIndex) {
            val ext = name.substring(dot + 1)
            if (ext.lowercase() in MARKDOWN_EXTENSIONS) {
                return name.substring(0, dot) to ".$ext"
            }
        }
        return name to DEFAULT_EXTENSION
    }

    private fun truncateUtf16Safe(input: String, maxLen: Int): String {
        if (input.length <= maxLen) return input
        var end = maxLen
        if (end > 0 && input[end - 1].isHighSurrogate()) {
            end -= 1
        }
        return input.substring(0, end)
    }
}
