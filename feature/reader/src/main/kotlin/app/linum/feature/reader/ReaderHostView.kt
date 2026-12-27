package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.PinchZoomStateMachine
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.RenderBlock
import app.linum.core.model.RenderBlockNavigation
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.TocEntry
import app.linum.core.model.ZoomState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Callbacks emitted by [ReaderHostView] on safe user interactions inside the Reading surface.
 */
interface ReaderCallbacks {
    fun onExternalWebLinkClicked(url: String)
    fun onEmailLinkClicked(mailtoUrl: String)
    fun onLinkBlocked(rawTarget: String)
    fun onZoomChanged(zoom: ZoomState) {}
    fun onTaskToggled(blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) {}
    fun onCodeBlockCopied(code: String) {}
    fun onCodeBlockCopyFailed() {}
    fun onLatexCopied(latex: String) {}
    fun onLatexCopyFailed() {}
}

/**
 * Self-contained host for Linum MD's high-speed virtualized Reading mode (`RecyclerView` +
 * `StaticLayout` custom Canvas views on the strict white/black document canvas), featuring
 * 120 fps GPU pinch-to-zoom preview, focal `ScrollAnchor`-preserving typographic reflow,
 * and a floating 1-tap `100%` reset zoom badge.
 */
class ReaderHostView(container: ViewGroup, private val callbacks: ReaderCallbacks) {

    private data class FocalAnchor(val anchor: ScrollAnchor, val focalViewportY: Float)

    private val context: Context = container.context
    private val palette = ReaderThemePalette.fromContext(context)
    private val layoutManager = LinearLayoutManager(context)
    private val adapter = ReaderBlockAdapter(
        palette = palette,
        onLinkTapped = ::handleLinkTapped,
        onTaskToggled = ::handleTaskToggled,
        onCopyCode = ::handleCopyCode,
        onCopyLatex = ::handleCopyLatex
    )
    private val pinchStateMachine = PinchZoomStateMachine()
    private val accessibilityManager: AccessibilityManager? =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

    private val recyclerView: RecyclerView = RecyclerView(context).apply {
        layoutParams = FrameLayout.LayoutParams(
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

    private val zoomBadgeText: TextView = TextView(context).apply {
        setTextColor(palette.chromeOnSurface)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SP)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        minWidth = palette.dp(60f)
        minHeight = palette.dp(36f)
        setPadding(palette.dp(14f), palette.dp(6f), palette.dp(14f), palette.dp(6f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val pillShape = GradientDrawable().apply {
            setColor(palette.chromeSurfaceHigh)
            cornerRadius = palette.dpF(18f)
            setStroke(palette.dp(1f), palette.chromeOutlineVariant)
        }
        background = RippleDrawable(ColorStateList.valueOf(palette.chromeOutlineVariant), pillShape, null)
    }

    // 48 dp accessible touch target wrapping the compact 36 dp floating zoom pill.
    private val zoomBadgeHitTarget: FrameLayout = FrameLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = palette.dp(14f)
        }
        minimumWidth = palette.dp(72f)
        minimumHeight = palette.dp(48f)
        setPadding(palette.dp(6f), palette.dp(6f), palette.dp(6f), palette.dp(6f))
        isClickable = false
        isFocusable = false
        visibility = View.GONE
        alpha = 0f
        addView(
            zoomBadgeText,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        setOnClickListener { view ->
            if (!pinchStateMachine.isActive && adapter.currentZoom.toPercent() != DEFAULT_ZOOM_PERCENT) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                resetZoom()
            }
        }
        ViewCompat.setAccessibilityDelegate(
            this,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (host.isClickable) {
                        info.className = Button::class.java.name
                    }
                }
            }
        )
    }

    private val pinchContainer: ReaderPinchContainer = ReaderPinchContainer(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(palette.docBackground)
        clipChildren = true
        clipToPadding = true
        addView(recyclerView)
        addView(zoomBadgeHitTarget)
    }

    private val currentBlocks: ArrayList<RenderBlock> = ArrayList()
    private var pendingAnchorRestore: FocalAnchor? = null
    private var pendingPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pendingLayoutChangeListener: View.OnLayoutChangeListener? = null
    private var badgeHideRunnable: Runnable? = null

    private var activeFocalAnchor: FocalAnchor? = null

    val root: View
        get() = pinchContainer

    val currentZoom: ZoomState
        get() = adapter.currentZoom

    val isPinchActive: Boolean
        get() = pinchStateMachine.isActive

    init {
        container.addView(pinchContainer)
    }

    /**
     * Synchronously commits a newly parsed [RenderBlock] list and optionally restores an exact [ScrollAnchor].
     */
    fun submitBlocks(blocks: List<RenderBlock>, restoreAnchor: ScrollAnchor? = null, isReadOnly: Boolean = false) {
        cancelActivePinchPreview()
        cancelPendingScroll()
        currentBlocks.clear()
        currentBlocks.addAll(blocks)
        adapter.submitBlocks(blocks, readOnly = isReadOnly)
        if (restoreAnchor != null && blocks.isNotEmpty()) {
            scrollToAnchorInternal(
                anchor = restoreAnchor,
                focalViewportY = null,
                estimatedScaleRatio = 1.0f
            )
        } else {
            pendingAnchorRestore = null
        }
    }

    /**
     * Updates a single rendered block in-place (for instant interactive task checkbox toggles)
     * without re-parsing or disturbing the current scroll position.
     */
    fun updateBlockAt(blockIndex: Int, updatedBlock: RenderBlock) {
        if (blockIndex !in currentBlocks.indices) return
        currentBlocks[blockIndex] = updatedBlock
        adapter.updateBlockAt(blockIndex, updatedBlock)
    }

    /**
     * Updates active search match highlights lazily across visible blocks only.
     */
    fun setSearchHighlight(highlight: ReaderSearchHighlight) {
        adapter.updateSearchHighlight(highlight)
    }

    /**
     * Extracts the flat Table of Contents (`H1`–`H6`) from the currently loaded blocks.
     */
    fun extractToc(): List<TocEntry> = RenderBlockNavigation.extractToc(currentBlocks)

    /**
     * Resolves a zero-based source [lineIndex] to its owning block index in `O(log n)` time.
     */
    fun findBlockIndexForLine(lineIndex: Int): Int =
        RenderBlockNavigation.findBlockIndexForLine(currentBlocks, lineIndex)

    /**
     * Returns the rendered [RenderBlock] at [blockIndex], or `null` if out of range.
     */
    fun blockAt(blockIndex: Int): RenderBlock? = currentBlocks.getOrNull(blockIndex)

    /**
     * Returns an immutable defensive copy of the currently rendered [RenderBlock]s for
     * off-main consumers such as native PDF export.
     */
    fun currentBlocksSnapshot(): List<RenderBlock> = ArrayList(currentBlocks)

    /**
     * Scrolls directly to [blockIndex] through the layout-guarded anchor path so Block `0`
     * never develops a blank top void on short documents.
     */
    fun scrollToBlockIndex(blockIndex: Int, preferUpperThird: Boolean = false) {
        val block = currentBlocks.getOrNull(blockIndex) ?: return
        val targetY = if (preferUpperThird && recyclerView.height > 0) {
            recyclerView.paddingTop.toFloat() + recyclerView.height / 4f
        } else {
            recyclerView.paddingTop.toFloat()
        }
        scrollToAnchorInternal(
            anchor = ScrollAnchor(lineIndex = block.startLine),
            focalViewportY = targetY,
            estimatedScaleRatio = 1.0f,
            explicitBlockIndex = blockIndex
        )
    }

    /**
     * Scrolls directly to source [lineIndex] positioned in the upper third of the viewport,
     * scrolling proportionally inside tall multi-line blocks (`CodeBlock`, `Table`, `Paragraph`)
     * while strictly preventing top voids above Block `0`.
     */
    fun scrollToLineInUpperThird(lineIndex: Int) {
        if (currentBlocks.isEmpty()) return
        val targetY = if (recyclerView.height > 0) {
            recyclerView.paddingTop.toFloat() + recyclerView.height / 4f
        } else {
            recyclerView.paddingTop.toFloat()
        }
        scrollToAnchorInternal(
            anchor = ScrollAnchor(lineIndex = lineIndex.coerceAtLeast(0)),
            focalViewportY = targetY,
            estimatedScaleRatio = 1.0f
        )
    }

    /**
     * Updates the typographic zoom scale while preserving the reader's current [ScrollAnchor].
     */
    fun setZoom(zoom: ZoomState, showBadge: Boolean = false) {
        cancelActivePinchPreview()
        val normalized = ZoomState(zoom.clampedScale)
        val previous = adapter.currentZoom
        if (!PinchZoomStateMachine.shouldCommitReflow(previous, normalized)) {
            if (showBadge) {
                showZoomBadge(normalized, announce = true)
                scheduleZoomBadgeAutoHide()
            }
            return
        }

        val pending = pendingAnchorRestore
        val anchor = pending?.anchor ?: captureScrollAnchor()
        val anchorFocalY = pending?.focalViewportY
        val scaleRatio = normalized.clampedScale / previous.clampedScale
        adapter.updateZoom(normalized)
        if (anchor != null && currentBlocks.isNotEmpty()) {
            scrollToAnchorInternal(
                anchor = anchor,
                focalViewportY = anchorFocalY,
                estimatedScaleRatio = scaleRatio
            )
        }
        if (showBadge) {
            showZoomBadge(normalized, announce = true)
            scheduleZoomBadgeAutoHide()
        }
    }

    /**
     * Updates Reading typography preferences ([typeface] and [columnWidth]) while preserving the
     * reader's current [ScrollAnchor].
     */
    fun setDisplayPreferences(typeface: ReaderTypeface, columnWidth: ColumnWidthPreference) {
        cancelActivePinchPreview()
        val pending = pendingAnchorRestore
        val anchor = pending?.anchor ?: captureScrollAnchor()
        val focalY = pending?.focalViewportY
        val changed = adapter.updateDisplayPreferences(typeface, columnWidth)
        if (changed && anchor != null && currentBlocks.isNotEmpty()) {
            scrollToAnchorInternal(
                anchor = anchor,
                focalViewportY = focalY,
                estimatedScaleRatio = 1.0f
            )
        }
    }

    /**
     * Resets zoom directly to `100%` (`ZoomState.DEFAULT_SCALE`) in one tap while preserving
     * reading position and emitting [ReaderCallbacks.onZoomChanged].
     */
    fun resetZoom() {
        val defaultZoom = ZoomState(ZoomState.DEFAULT_SCALE)
        val changed = PinchZoomStateMachine.shouldCommitReflow(adapter.currentZoom, defaultZoom)
        setZoom(defaultZoom, showBadge = true)
        if (changed) {
            callbacks.onZoomChanged(defaultZoom)
        }
    }

    /**
     * Cancels any active pinch-to-zoom preview transform and stops active scroll momentum before
     * leaving Reading mode so captured anchors reflect true committed layout.
     */
    fun prepareForModeExit() {
        cancelActivePinchPreview()
        recyclerView.stopScroll()
    }

    /**
     * Cancels any pending deferred anchor restore before fresh blocks are submitted.
     */
    fun clearPendingAnchorRestore() {
        cancelPendingScroll()
        pendingAnchorRestore = null
    }

    /**
     * Captures the reader's current source-level [ScrollAnchor] from the topmost visible block,
     * or returns `null` when no blocks have been committed and laid out yet.
     */
    fun captureScrollAnchor(): ScrollAnchor? {
        if (currentBlocks.isEmpty() || adapter.itemCount == 0) return null
        val pending = pendingAnchorRestore
        if (pending != null) return pending.anchor

        val firstPos = layoutManager.findFirstVisibleItemPosition()
        if (firstPos == RecyclerView.NO_POSITION) return null
        val block = adapter.blockAt(firstPos) ?: return null
        val child = layoutManager.findViewByPosition(firstPos) ?: return null
        if (child.height <= 0) return null

        val hiddenFraction = ReaderScrollMath.captureFocalBlockFraction(
            childTopPx = child.top,
            childHeightPx = child.height,
            focalYPx = recyclerView.paddingTop.toFloat()
        )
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
        scrollToAnchorInternal(anchor = anchor, focalViewportY = null, estimatedScaleRatio = 1.0f)
    }

    private fun captureFocalAnchorAtViewportY(focalY: Float): FocalAnchor? {
        if (currentBlocks.isEmpty() || adapter.itemCount == 0 || recyclerView.childCount == 0) return null

        // If the entire document fits inside the viewport starting at top, stay cleanly pinned to block 0.
        val firstBlockView = layoutManager.findViewByPosition(0)
        if (firstBlockView != null &&
            firstBlockView.top >= recyclerView.paddingTop &&
            !recyclerView.canScrollVertically(1)
        ) {
            return FocalAnchor(
                anchor = ScrollAnchor(lineIndex = 0),
                focalViewportY = recyclerView.paddingTop.toFloat()
            )
        }

        var targetChild: View? = null
        var firstValidChild: View? = null
        var lastValidChild: View? = null
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            if (child.height <= 0) continue
            if (firstValidChild == null) firstValidChild = child
            lastValidChild = child
            if (focalY >= child.top && focalY <= child.bottom) {
                targetChild = child
                break
            }
        }

        val chosen = targetChild ?: if (firstValidChild != null && focalY < firstValidChild.top) {
            firstValidChild
        } else {
            lastValidChild
        } ?: return null

        val adapterPos = recyclerView.getChildAdapterPosition(chosen)
        if (adapterPos == RecyclerView.NO_POSITION) return null
        val block = adapter.blockAt(adapterPos) ?: return null
        val clampedFocalY = focalY.coerceIn(chosen.top.toFloat(), chosen.bottom.toFloat())
        val fraction = ReaderScrollMath.captureFocalBlockFraction(
            childTopPx = chosen.top,
            childHeightPx = chosen.height,
            focalYPx = clampedFocalY
        )
        return FocalAnchor(
            anchor = ReaderScrollMath.encodeAnchor(block, fraction),
            focalViewportY = clampedFocalY
        )
    }

    private fun scrollToAnchorInternal(
        anchor: ScrollAnchor,
        focalViewportY: Float?,
        estimatedScaleRatio: Float,
        explicitBlockIndex: Int? = null
    ) {
        cancelPendingScroll()
        if (currentBlocks.isEmpty()) {
            pendingAnchorRestore = null
            return
        }
        val blockIdx = explicitBlockIndex?.takeIf { it in currentBlocks.indices }
            ?: RenderBlockNavigation.findBlockIndexForLine(currentBlocks, anchor.lineIndex)
        if (blockIdx !in currentBlocks.indices) {
            pendingAnchorRestore = null
            return
        }

        val targetY = focalViewportY ?: recyclerView.paddingTop.toFloat()
        val blockFraction = ReaderScrollMath.decodeBlockFraction(currentBlocks[blockIdx], anchor)
        pendingAnchorRestore = FocalAnchor(anchor, targetY)

        // Pre-position with estimated post-reflow offset to avoid a 1-frame visual jump.
        val existingChild = layoutManager.findViewByPosition(blockIdx)
        val initialOffsetPx = if (existingChild != null && existingChild.height > 0) {
            val estHeight = (existingChild.height * estimatedScaleRatio).roundToInt().coerceAtLeast(1)
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = blockIdx,
                childHeightPx = estHeight,
                blockFraction = blockFraction,
                focalYPx = targetY,
                paddingTopPx = recyclerView.paddingTop
            )
        } else if (blockIdx == 0) {
            0
        } else {
            (targetY - recyclerView.paddingTop.toFloat()).roundToInt()
        }
        layoutManager.scrollToPositionWithOffset(blockIdx, initialOffsetPx)

        val isReadyForPreDraw = recyclerView.isAttachedToWindow &&
            recyclerView.isShown &&
            recyclerView.width > 0 &&
            recyclerView.height > 0

        if (isReadyForPreDraw) {
            var remainingCorrectionPasses = MAX_PRE_DRAW_PASSES
            val listener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (remainingCorrectionPasses <= 0 || blockIdx !in currentBlocks.indices) {
                        removePreDrawListener(this)
                        pendingAnchorRestore = null
                        return true
                    }
                    remainingCorrectionPasses -= 1

                    val needsRelayout = applyExactPostLayoutCorrection(blockIdx, blockFraction, targetY)
                    if (needsRelayout && remainingCorrectionPasses > 0) {
                        return false
                    }
                    removePreDrawListener(this)
                    pendingAnchorRestore = null
                    return !needsRelayout
                }
            }
            pendingPreDrawListener = listener
            recyclerView.viewTreeObserver.addOnPreDrawListener(listener)
        } else {
            // Defer exact correction until RecyclerView is visible and laid out (e.g., hidden in Edit mode).
            val layoutListener = object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int
                ) {
                    if (!v.isShown || v.width <= 0 || v.height <= 0) return
                    removeLayoutChangeListener(this)
                    if (blockIdx in currentBlocks.indices) {
                        val adjusted = applyExactPostLayoutCorrection(blockIdx, blockFraction, targetY)
                        if (adjusted) {
                            // Hand off to OnPreDrawListener now that RecyclerView is laid out so
                            // frame 1 never draws at offset 0 before snapping to exactOffsetPx.
                            scrollToAnchorInternal(
                                anchor = anchor,
                                focalViewportY = targetY,
                                estimatedScaleRatio = 1.0f,
                                explicitBlockIndex = blockIdx
                            )
                            return
                        }
                    }
                    pendingAnchorRestore = null
                }
            }
            pendingLayoutChangeListener = layoutListener
            recyclerView.addOnLayoutChangeListener(layoutListener)
            // Guarantee a layout pass when becoming visible even if cached MeasureSpecs match.
            recyclerView.requestLayout()
        }
    }

    /**
     * Adjusts the laid-out position of [blockIdx] to match [targetY] while guaranteeing zero
     * blank void above block `0` (including on short documents and zoom-outs near the document start).
     *
     * Returns `true` when `scrollToPositionWithOffset` was invoked to correct the layout.
     */
    private fun applyExactPostLayoutCorrection(blockIdx: Int, blockFraction: Float, targetY: Float): Boolean {
        val firstBlockView = layoutManager.findViewByPosition(0)
        if (firstBlockView != null && firstBlockView.top > recyclerView.paddingTop) {
            layoutManager.scrollToPositionWithOffset(0, 0)
            return true
        }

        val child = layoutManager.findViewByPosition(blockIdx) ?: return false
        if (child.height <= 0) return false

        val rawExactOffsetPx = ReaderScrollMath.computeFocalLayoutOffsetPx(
            blockIndex = blockIdx,
            childHeightPx = child.height,
            blockFraction = blockFraction,
            focalYPx = targetY,
            paddingTopPx = recyclerView.paddingTop
        )
        val currentOffsetPx = child.top - recyclerView.paddingTop
        val exactOffsetPx = if (firstBlockView != null) {
            // Never push block 0 below paddingTop when near the start of the document.
            val maxDownShiftPx = (recyclerView.paddingTop - firstBlockView.top).coerceAtLeast(0)
            rawExactOffsetPx.coerceAtMost(currentOffsetPx + maxDownShiftPx)
        } else {
            rawExactOffsetPx
        }

        if (abs(currentOffsetPx - exactOffsetPx) > PRE_DRAW_TOLERANCE_PX) {
            layoutManager.scrollToPositionWithOffset(blockIdx, exactOffsetPx)
            return true
        }
        return false
    }

    private fun removePreDrawListener(listener: ViewTreeObserver.OnPreDrawListener) {
        if (pendingPreDrawListener === listener) {
            pendingPreDrawListener = null
        }
        val vto = recyclerView.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun removeLayoutChangeListener(listener: View.OnLayoutChangeListener) {
        if (pendingLayoutChangeListener === listener) {
            pendingLayoutChangeListener = null
        }
        recyclerView.removeOnLayoutChangeListener(listener)
    }

    private fun cancelPendingScroll() {
        pendingPreDrawListener?.let { removePreDrawListener(it) }
        pendingLayoutChangeListener?.let { removeLayoutChangeListener(it) }
    }

    private fun cancelActivePinchPreview() {
        val wasActive = pinchStateMachine.isActive
        if (wasActive) {
            pinchStateMachine.onGestureCancel()
        }
        activeFocalAnchor = null
        resetRecyclerPreviewTransform()
        if (wasActive) {
            hideZoomBadgeImmediately()
        } else if (zoomBadgeHitTarget.visibility == View.VISIBLE) {
            scheduleZoomBadgeAutoHide()
        }
    }

    private fun hideZoomBadgeImmediately() {
        cancelBadgeHideCallbacks()
        zoomBadgeHitTarget.alpha = 0f
        zoomBadgeHitTarget.visibility = View.GONE
        zoomBadgeHitTarget.isClickable = false
        zoomBadgeHitTarget.isFocusable = false
        zoomBadgeHitTarget.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
    }

    private fun resetRecyclerPreviewTransform() {
        if (recyclerView.scaleX != 1f) recyclerView.scaleX = 1f
        if (recyclerView.scaleY != 1f) recyclerView.scaleY = 1f
        if (recyclerView.translationX != 0f) recyclerView.translationX = 0f
        if (recyclerView.translationY != 0f) recyclerView.translationY = 0f
    }

    private fun showZoomBadge(zoom: ZoomState, announce: Boolean) {
        cancelBadgeHideCallbacks()
        val pct = zoom.toPercent()
        val canReset = pct != DEFAULT_ZOOM_PERCENT
        zoomBadgeText.text = context.getString(R.string.reader_zoom_percent, pct)
        zoomBadgeHitTarget.isClickable = canReset
        zoomBadgeHitTarget.isFocusable = canReset
        zoomBadgeHitTarget.contentDescription = if (canReset) {
            context.getString(R.string.reader_zoom_reset_cd, pct)
        } else {
            context.getString(R.string.reader_zoom_default_cd, pct)
        }
        zoomBadgeHitTarget.accessibilityLiveRegion = if (announce) {
            View.ACCESSIBILITY_LIVE_REGION_POLITE
        } else {
            View.ACCESSIBILITY_LIVE_REGION_NONE
        }
        zoomBadgeHitTarget.visibility = View.VISIBLE
        zoomBadgeHitTarget.alpha = 1f
    }

    private fun scheduleZoomBadgeAutoHide() {
        cancelBadgeHideCallbacks()
        val hideAction = Runnable {
            badgeHideRunnable = null
            zoomBadgeHitTarget.animate()
                .alpha(0f)
                .setDuration(BADGE_FADE_OUT_MS)
                .withEndAction {
                    zoomBadgeHitTarget.visibility = View.GONE
                    zoomBadgeHitTarget.isClickable = false
                    zoomBadgeHitTarget.isFocusable = false
                    zoomBadgeHitTarget.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
                }
                .start()
        }
        badgeHideRunnable = hideAction
        zoomBadgeHitTarget.postDelayed(hideAction, computeBadgeAutoHideDelayMs())
    }

    private fun computeBadgeAutoHideDelayMs(): Long {
        val baseMs = LinumTokens.ZOOM_BADGE_AUTO_HIDE_MS.toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val am = accessibilityManager
            if (am != null) {
                return am.getRecommendedTimeoutMillis(
                    baseMs,
                    AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT
                ).toLong().coerceAtLeast(LinumTokens.ZOOM_BADGE_AUTO_HIDE_MS)
            }
        }
        return LinumTokens.ZOOM_BADGE_AUTO_HIDE_MS
    }

    private fun cancelBadgeHideCallbacks() {
        badgeHideRunnable?.let { zoomBadgeHitTarget.removeCallbacks(it) }
        badgeHideRunnable = null
        zoomBadgeHitTarget.animate().cancel()
    }

    private fun handleTaskToggled(blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) {
        callbacks.onTaskToggled(blockIndex, item, newChecked)
    }

    private fun handleCopyCode(code: String): Boolean = copyTextToClipboard(
        text = code,
        label = CLIP_LABEL_CODE,
        onSuccess = { callbacks.onCodeBlockCopied(code) },
        onFailure = { callbacks.onCodeBlockCopyFailed() }
    )

    private fun handleCopyLatex(latex: String): Boolean = copyTextToClipboard(
        text = latex,
        label = CLIP_LABEL_LATEX,
        onSuccess = { callbacks.onLatexCopied(latex) },
        onFailure = { callbacks.onLatexCopyFailed() }
    )

    private fun copyTextToClipboard(
        text: String,
        label: String,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ): Boolean {
        if (text.isEmpty() || text.length > MAX_CLIPBOARD_CHARS) {
            onFailure()
            return false
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: run {
                onFailure()
                return false
            }
        return try {
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            onSuccess()
            true
        } catch (_: RuntimeException) {
            // Guards Binder TransactionTooLargeException and managed-profile SecurityException.
            onFailure()
            false
        }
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

    @SuppressLint("ViewConstructor")
    private inner class ReaderPinchContainer(context: Context) : FrameLayout(context) {
        private var interceptingPinch: Boolean = false
        private var touchStartedOnBadge: Boolean = false

        private val scaleGestureDetector: ScaleGestureDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (currentBlocks.isEmpty() || recyclerView.width <= 0 || recyclerView.height <= 0) {
                        return false
                    }
                    val pivotX = recyclerView.width / 2f
                    val pivotY = detector.focusY.coerceIn(0f, recyclerView.height.toFloat())

                    // Prevent any stale pending reflow listener from scrolling underneath the live scale transform.
                    val captured = if (recyclerView.childCount > 0) {
                        cancelPendingScroll()
                        pendingAnchorRestore = null
                        captureFocalAnchorAtViewportY(pivotY)
                    } else {
                        pendingAnchorRestore
                    }
                    activeFocalAnchor = captured

                    // Lock pivot once at gesture start so scaling never jumps mid-pinch.
                    recyclerView.pivotX = pivotX
                    recyclerView.pivotY = pivotY
                    val initialFrame = pinchStateMachine.onGestureStart(adapter.currentZoom)
                    showZoomBadge(initialFrame.targetZoom, announce = false)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!pinchStateMachine.isActive) return false
                    val frame = pinchStateMachine.onScaleFactor(detector.scaleFactor)
                    recyclerView.scaleX = frame.visualScaleRatio
                    recyclerView.scaleY = frame.visualScaleRatio
                    showZoomBadge(frame.targetZoom, announce = false)
                    if (frame.triggerHaptic) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (!pinchStateMachine.isActive) return
                    val previousZoom = adapter.currentZoom
                    val targetZoom = pinchStateMachine.onGestureEnd()
                    val focal = activeFocalAnchor
                    activeFocalAnchor = null

                    resetRecyclerPreviewTransform()

                    if (PinchZoomStateMachine.shouldCommitReflow(previousZoom, targetZoom)) {
                        val scaleRatio = targetZoom.clampedScale / previousZoom.clampedScale
                        adapter.updateZoom(targetZoom)
                        if (focal != null && currentBlocks.isNotEmpty()) {
                            scrollToAnchorInternal(
                                anchor = focal.anchor,
                                focalViewportY = focal.focalViewportY,
                                estimatedScaleRatio = scaleRatio
                            )
                        }
                        showZoomBadge(targetZoom, announce = true)
                        callbacks.onZoomChanged(targetZoom)
                    }
                    scheduleZoomBadgeAutoHide()
                }
            }
        ).apply {
            // Strictly two-finger pinch-to-zoom – never hijack single-finger double-tap gestures.
            isQuickScaleEnabled = false
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val action = ev.actionMasked

            // Abort any active pinch preview BEFORE ScaleGestureDetector sees ACTION_CANCEL / disrupted ACTION_DOWN,
            // because AOSP ScaleGestureDetector synchronously invokes onScaleEnd() on those events.
            if ((action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_DOWN) &&
                pinchStateMachine.isActive
            ) {
                cancelActivePinchPreview()
            }

            if (action == MotionEvent.ACTION_DOWN) {
                interceptingPinch = false
                touchStartedOnBadge = isEventOnVisibleBadge(ev)
                if (touchStartedOnBadge) {
                    // Keep the pill solid and alive throughout an active tap so fade-out cannot drop it.
                    cancelBadgeHideCallbacks()
                    zoomBadgeHitTarget.alpha = 1f
                }
            }

            if (touchStartedOnBadge) {
                val handled = super.dispatchTouchEvent(ev)
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    touchStartedOnBadge = false
                    if (zoomBadgeHitTarget.visibility == View.VISIBLE && badgeHideRunnable == null) {
                        scheduleZoomBadgeAutoHide()
                    }
                }
                return handled
            }

            val shouldFeedDetector = currentBlocks.isNotEmpty() ||
                interceptingPinch ||
                scaleGestureDetector.isInProgress
            if (shouldFeedDetector) {
                if (action == MotionEvent.ACTION_POINTER_DOWN &&
                    ev.pointerCount >= 2 &&
                    !interceptingPinch &&
                    currentBlocks.isNotEmpty()
                ) {
                    interceptingPinch = true
                    cancelRecyclerTouch(ev)
                }
                scaleGestureDetector.onTouchEvent(ev)
            }

            if (interceptingPinch) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    interceptingPinch = false
                }
                return true
            }

            return super.dispatchTouchEvent(ev)
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE || !isShown) {
                interceptingPinch = false
                touchStartedOnBadge = false
                cancelActivePinchPreview()
                return
            }
            val pending = pendingAnchorRestore
            if (pending != null &&
                currentBlocks.isNotEmpty() &&
                recyclerView.isAttachedToWindow &&
                recyclerView.width > 0 &&
                recyclerView.height > 0
            ) {
                scrollToAnchorInternal(
                    anchor = pending.anchor,
                    focalViewportY = pending.focalViewportY,
                    estimatedScaleRatio = 1.0f
                )
            }
        }

        override fun onDetachedFromWindow() {
            interceptingPinch = false
            touchStartedOnBadge = false
            cancelActivePinchPreview()
            cancelPendingScroll()
            cancelBadgeHideCallbacks()
            super.onDetachedFromWindow()
        }

        private fun isEventOnVisibleBadge(ev: MotionEvent): Boolean {
            if (zoomBadgeHitTarget.visibility != View.VISIBLE || !zoomBadgeHitTarget.isClickable) {
                return false
            }
            val x = ev.x
            val y = ev.y
            return x >= zoomBadgeHitTarget.left &&
                x <= zoomBadgeHitTarget.right &&
                y >= zoomBadgeHitTarget.top &&
                y <= zoomBadgeHitTarget.bottom
        }

        private fun cancelRecyclerTouch(sourceEvent: MotionEvent) {
            val cancelEvent = MotionEvent.obtain(sourceEvent)
            try {
                cancelEvent.action = MotionEvent.ACTION_CANCEL
                recyclerView.dispatchTouchEvent(cancelEvent)
            } finally {
                cancelEvent.recycle()
            }
        }
    }

    private companion object {
        const val BADGE_TEXT_SP: Float = 13f
        const val BADGE_FADE_OUT_MS: Long = 200L
        const val DEFAULT_ZOOM_PERCENT: Int = 100
        const val PRE_DRAW_TOLERANCE_PX: Int = 2
        const val MAX_PRE_DRAW_PASSES: Int = 2
        const val MAX_CLIPBOARD_CHARS: Int = 250_000
        const val CLIP_LABEL_CODE: String = "Linum MD Code"
        const val CLIP_LABEL_LATEX: String = "Linum MD LaTeX"
    }
}
