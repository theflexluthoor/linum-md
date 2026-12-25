package app.linum.feature.reader

import app.linum.core.model.DocumentId
import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState

/**
 * Read-only virtualized Markdown surface contract supporting pinch-to-zoom
 * and exact line-anchor handoff to the Editor.
 */
data class ReaderUiState(
    val documentId: DocumentId? = null,
    val blocks: List<RenderBlock> = emptyList(),
    val anchor: ScrollAnchor = ScrollAnchor(lineIndex = 0),
    val zoom: ZoomState = ZoomState()
)
