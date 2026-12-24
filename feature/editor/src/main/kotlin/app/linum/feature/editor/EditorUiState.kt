package app.linum.feature.editor

import app.linum.core.model.DocumentId
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState

/**
 * Dedicated editing mode contract backed by the shared Rust `Rope` document
 * with viewport-only Markdown syntax highlighting and pinch-to-zoom.
 */
data class EditorUiState(
    val documentId: DocumentId? = null,
    val anchor: ScrollAnchor = ScrollAnchor(lineIndex = 0),
    val zoom: ZoomState = ZoomState(),
    val isDirty: Boolean = false
)
