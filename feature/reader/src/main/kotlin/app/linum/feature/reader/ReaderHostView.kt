package app.linum.feature.reader

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.model.RenderBlock
import app.linum.core.model.RenderBlockNavigation
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState

/**
 * Callbacks emitted by [ReaderHostView] on safe user interactions inside the Reading surface.
 */
interface ReaderCallbacks {
    fun onExternalWebLinkClicked(url: String)
    fun onEmailLinkClicked(mailtoUrl: String)
    fun onLinkBlocked(rawTarget: String)
}

/**
 * Self-contained host for Linum MD's high-speed virtualized Reading mode (`RecyclerView` +
 * `StaticLayout` custom Canvas views on the strict white/black document canvas).
 */
class ReaderHostView(container: ViewGroup, private val callbacks: ReaderCallbacks) {
    private val palette = ReaderThemePalette.fromContext(container.context)
    private val layoutManager = LinearLayoutManager(container.context)
    private val adapter = ReaderBlockAdapter(palette, ::handleLinkTapped)

    private val recyclerView: RecyclerView = RecyclerView(container.context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(palette.docBackground)
        clipToPadding = false
        itemAnimator = null
        layoutManager = this@ReaderHostView.layoutManager
        adapter = this@ReaderHostView.adapter
        setPadding(0, palette.dp(16f), 0, palette.dp(32f))
    }

    private var currentBlocks: List<RenderBlock> = emptyList()
    private var pendingAnchorRestore: ScrollAnchor? = null
    private var pendingScrollRunnable: Runnable? = null

    val root: View
        get() = recyclerView

    init {
        container.addView(recyclerView)
    }

    /**
     * Synchronously commits a newly parsed [RenderBlock] list and optionally restores an exact [ScrollAnchor].
     */
    fun submitBlocks(blocks: List<RenderBlock>, restoreAnchor: ScrollAnchor? = null) {
        cancelPendingScroll()
        currentBlocks = blocks
        adapter.submitBlocks(blocks)
        if (restoreAnchor != null && blocks.isNotEmpty()) {
            scrollToAnchor(restoreAnchor)
        } else {
            pendingAnchorRestore = null
        }
    }

    /**
     * Updates the typographic zoom scale while preserving the reader's current [ScrollAnchor].
     */
    fun setZoom(zoom: ZoomState) {
        val anchor = pendingAnchorRestore ?: captureScrollAnchor()
        adapter.updateZoom(zoom)
        if (anchor != null && currentBlocks.isNotEmpty()) {
            scrollToAnchor(anchor)
        }
    }

    /**
     * Captures the reader's current source-level [ScrollAnchor] from the topmost visible block,
     * or returns `null` when no blocks have been committed and laid out yet.
     */
    fun captureScrollAnchor(): ScrollAnchor? {
        if (currentBlocks.isEmpty() || adapter.itemCount == 0) return null
        val pending = pendingAnchorRestore
        if (pending != null) return pending

        val firstPos = layoutManager.findFirstVisibleItemPosition()
        if (firstPos == RecyclerView.NO_POSITION) return null
        val block = adapter.blockAt(firstPos) ?: return null
        val child = layoutManager.findViewByPosition(firstPos) ?: return null
        if (child.height <= 0) return null

        val hiddenPx = (recyclerView.paddingTop - child.top).coerceAtLeast(0)
        val hiddenFraction = (hiddenPx.toFloat() / child.height.toFloat()).coerceIn(0f, 1f)
        return ReaderScrollMath.encodeAnchor(block, hiddenFraction)
    }

    /**
     * Scrolls directly to the block corresponding to zero-based [lineIndex] in `O(log n)` time.
     */
    fun scrollToLine(lineIndex: Int) {
        scrollToAnchor(ScrollAnchor(lineIndex = lineIndex.coerceAtLeast(0)))
    }

    /**
     * Restores an exact [ScrollAnchor] position (including sub-block fractional offset) after
     * mode switching, document reload, or zoom reflow.
     */
    fun scrollToAnchor(anchor: ScrollAnchor) {
        cancelPendingScroll()
        if (currentBlocks.isEmpty()) {
            pendingAnchorRestore = null
            return
        }
        val blockIdx = RenderBlockNavigation.findBlockIndexForLine(currentBlocks, anchor.lineIndex)
        if (blockIdx !in currentBlocks.indices) {
            pendingAnchorRestore = null
            return
        }

        val blockFraction = ReaderScrollMath.decodeBlockFraction(currentBlocks[blockIdx], anchor)
        pendingAnchorRestore = anchor
        layoutManager.scrollToPositionWithOffset(blockIdx, 0)

        val applyOffsetRunnable = Runnable {
            pendingScrollRunnable = null
            if (blockFraction > SUB_BLOCK_OFFSET_EPSILON && blockIdx in currentBlocks.indices) {
                val child = layoutManager.findViewByPosition(blockIdx)
                if (child != null && child.height > 0) {
                    val offsetPx = -(child.height * blockFraction).toInt()
                    layoutManager.scrollToPositionWithOffset(blockIdx, offsetPx)
                }
            }
            pendingAnchorRestore = null
        }
        pendingScrollRunnable = applyOffsetRunnable
        recyclerView.post(applyOffsetRunnable)
    }

    private fun cancelPendingScroll() {
        pendingScrollRunnable?.let { recyclerView.removeCallbacks(it) }
        pendingScrollRunnable = null
    }

    private fun handleLinkTapped(rawTarget: String) {
        when (val action = SafeLinkPolicy.classify(rawTarget)) {
            is SafeLinkAction.ExternalWeb -> callbacks.onExternalWebLinkClicked(action.url)

            is SafeLinkAction.Email -> callbacks.onEmailLinkClicked(action.mailtoUrl)

            is SafeLinkAction.HeadingAnchor -> {
                val idx = ReaderTypography.findHeadingBlockIndexForSlug(currentBlocks, action.slug)
                if (idx >= 0) {
                    cancelPendingScroll()
                    pendingAnchorRestore = null
                    layoutManager.scrollToPositionWithOffset(idx, 0)
                }
            }

            is SafeLinkAction.Blocked -> callbacks.onLinkBlocked(action.rawTarget)
        }
    }

    private companion object {
        const val SUB_BLOCK_OFFSET_EPSILON: Float = 0.001f
    }
}
