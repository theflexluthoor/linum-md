package app.linum.feature.editor

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.NoCopySpan
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.ArrowKeyMovementMethod
import android.text.style.CharacterStyle
import android.text.style.ParagraphStyle
import android.text.style.SuggestionSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.DocumentSession
import app.linum.core.model.EditorTypeface
import app.linum.core.model.HighlightSpan
import app.linum.core.model.PinchZoomStateMachine
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Callbacks emitted by [EditorHostView] on incremental user edits, zoom commits, and caret moves.
 */
interface EditorCallbacks {
    fun onDocumentEdited(startUtf16: Int, beforeLenUtf16: Int, inserted: String, allowCoalesce: Boolean = true)
    fun onUndoRequested() {}
    fun onRedoRequested() {}
    fun onZoomChanged(zoom: ZoomState) {}
    fun onSelectionChanged(selectionStartUtf16: Int, selectionEndUtf16: Int) {}
}

/**
 * Self-contained host for Linum MD's lightweight viewport-only Markdown editor on the strict
 * white/black document canvas, featuring:
 * - Single-flight coalesced off-main incremental Rust syntax highlighting strictly for visible
 *   logical lines (`+24`-line overscan cushion) using non-metric `EditorTokenSpan` objects and
 *   live-coordinate span diffing.
 * - 120 fps GPU pinch-to-zoom preview, focal `ScrollAnchor`-preserving reflow, and a floating
 *   1-tap `100%` reset zoom badge matching `ReaderHostView`.
 * - Plain-text paste and drag-and-drop hygiene so external rich HTML spans never contaminate the
 *   Markdown buffer.
 */
class EditorHostView(
    container: ViewGroup,
    private val coroutineScope: CoroutineScope,
    private val callbacks: EditorCallbacks
) {

    private data class FocalAnchor(val anchor: ScrollAnchor, val focalViewportY: Float, val alignCursor: Boolean)

    private val context: Context = container.context
    private val palette = EditorThemePalette.fromContext(context)
    private val pinchStateMachine = PinchZoomStateMachine()
    private val lineIndex = EditorLineIndex()
    private val accessibilityManager: AccessibilityManager? =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private val inputMethodManager: InputMethodManager? =
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

    private val attachedSpans: ArrayList<EditorTokenSpan> = ArrayList()
    private var activeSession: DocumentSession? = null
    private var isDocumentBound: Boolean = false
    private var bufferVersion: Long = 0L
    private var highlightedVersion: Long = -1L
    private var highlightedRange: IntRange = IntRange.EMPTY
    private var committedZoom: ZoomState = ZoomState()
    private var editorTypeface: EditorTypeface = EditorTypeface.SANS
    private var columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
    private var readOnlyState: Boolean = false
    private var suppressTextCallbacks: Boolean = false
    private var pendingHighlightAfterLayout: Boolean = false

    // Single-flight coalescing state for non-cancellable native JNI highlightViewport calls.
    private var highlightJob: Job? = null
    private var highlightRescanNeeded: Boolean = false
    private var highlightRescanForce: Boolean = false
    private var highlightRescanDebounceMs: Long = Long.MAX_VALUE
    private var failedHighlightVersion: Long = -1L
    private var failedHighlightStart: Int = -1
    private var failedHighlightCount: Int = -1

    private var pendingAnchorRestore: FocalAnchor? = null
    private var pendingPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pendingLayoutChangeListener: View.OnLayoutChangeListener? = null
    private var badgeHideRunnable: Runnable? = null
    private var activeFocalAnchor: FocalAnchor? = null

    private val editText: EditorEditText = EditorEditText(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        background = null
        gravity = Gravity.TOP or Gravity.START
        hint = context.getString(R.string.editor_hint)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = EDITOR_INPUT_TYPE
        typeface = Typeface.SANS_SERIF
        setLineSpacing(0f, LinumTokens.EDITOR_LINE_HEIGHT_MULTIPLIER)
        setTextColor(palette.docText)
        setHintTextColor(palette.docTextSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, EditorTypography.textSizeSp(committedZoom))
        val hPad = EditorTypography.computeHorizontalPaddingPx(0, palette.density)
        setPadding(
            hPad,
            palette.dp(EditorTypography.TOP_PADDING_DP),
            hPad,
            palette.dp(EditorTypography.BOTTOM_PADDING_DP)
        )
    }

    private val scrollView: EditorScrollView = EditorScrollView(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(palette.docBackground)
        isFillViewport = true
        isVerticalScrollBarEnabled = true
        clipToPadding = false
        addView(editText)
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
            if (!pinchStateMachine.isActive && committedZoom.toPercent() != DEFAULT_ZOOM_PERCENT) {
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

    private val pinchContainer: EditorPinchContainer = EditorPinchContainer(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(palette.docBackground)
        clipChildren = true
        clipToPadding = true
        addView(scrollView)
        addView(zoomBadgeHitTarget)
    }

    val root: View
        get() = pinchContainer

    val currentZoom: ZoomState
        get() = committedZoom

    val isPinchActive: Boolean
        get() = pinchStateMachine.isActive

    val isReadOnly: Boolean
        get() = readOnlyState

    val isBoundToDocument: Boolean
        get() = isDocumentBound

    val selectionStartUtf16: Int
        get() = editText.selectionStart.coerceAtLeast(0)

    val selectionEndUtf16: Int
        get() = editText.selectionEnd.coerceAtLeast(0)

    init {
        attachPlainTextContentFilter()
        attachTextWatcher()
        container.addView(pinchContainer)
    }

    /**
     * Returns the current Markdown buffer contents lazily on demand (for saves, debounced
     * recovery snapshots, or Reading-mode transitions) rather than allocating on every keystroke.
     */
    fun currentText(): String = editText.text?.toString().orEmpty()

    /**
     * Returns `true` in `O(1)` time when the bound editor buffer is non-empty and ends with `'\n'`.
     */
    fun endsWithNewline(): Boolean {
        val editable = editText.text
        return editable != null && editable.isNotEmpty() && editable[editable.length - 1] == '\n'
    }

    /**
     * Binds a Markdown document and its live Rust [DocumentSession] into the editor, rebuilding
     * the UTF-16 logical line index, restoring [restoreAnchor] and optional selection range, and
     * triggering viewport-only syntax highlighting.
     */
    fun bindDocument(
        text: String,
        session: DocumentSession?,
        isReadOnly: Boolean = false,
        restoreAnchor: ScrollAnchor? = null,
        restoreSelectionStart: Int = -1,
        restoreSelectionEnd: Int = -1
    ) {
        cancelActivePinchPreview()
        cancelPendingScroll()
        resetHighlightRunner()

        activeSession = session
        isDocumentBound = true
        attachedSpans.clear()
        highlightedRange = IntRange.EMPTY
        highlightedVersion = -1L
        bufferVersion += 1L

        suppressTextCallbacks = true
        scrollView.suppressChildRectRequests = true
        try {
            applyReadOnlyMode(isReadOnly)
            editText.setText(text)
            lineIndex.reset(text)
            if (restoreSelectionStart >= 0) {
                val len = text.length
                val selStart = restoreSelectionStart.coerceIn(0, len)
                val selEnd = if (restoreSelectionEnd >= 0) {
                    restoreSelectionEnd.coerceIn(selStart, len)
                } else {
                    selStart
                }
                editText.setSelection(selStart, selEnd)
            }
        } finally {
            suppressTextCallbacks = false
        }

        if (restoreAnchor != null) {
            scrollToAnchorInternal(
                anchor = restoreAnchor,
                focalViewportY = 0f,
                alignCursor = restoreSelectionStart < 0 && restoreAnchor.lineIndex > 0
            )
        } else {
            pendingAnchorRestore = null
            scrollView.suppressChildRectRequests = false
            scrollView.scrollTo(0, 0)
        }

        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
    }

    /**
     * Applies an external incremental UTF-16 edit (for example, an interactive task toggle in
     * Reading mode) without firing [EditorCallbacks.onDocumentEdited] or resetting cursor/scroll.
     */
    fun applyExternalEdit(
        startUtf16: Int,
        endUtf16: Int,
        replacement: String,
        expectedPreviousLength: Int,
        fallbackFullText: String
    ) {
        if (!isDocumentBound) return
        suppressTextCallbacks = true
        try {
            val editable = editText.text
            if (editable != null &&
                editable.length == expectedPreviousLength &&
                startUtf16 >= 0 &&
                endUtf16 >= startUtf16 &&
                endUtf16 <= editable.length
            ) {
                editable.replace(startUtf16, endUtf16, replacement)
                if (lineIndex.textLengthUtf16 == expectedPreviousLength) {
                    lineIndex.applyEdit(startUtf16, endUtf16 - startUtf16, replacement)
                } else {
                    lineIndex.reset(editable)
                }
            } else {
                attachedSpans.clear()
                editText.setText(fallbackFullText)
                lineIndex.reset(fallbackFullText)
            }
        } finally {
            suppressTextCallbacks = false
        }

        bufferVersion += 1L
        highlightedVersion = -1L
        highlightedRange = IntRange.EMPTY
        clearFailedHighlightKey()
        if (pinchContainer.isShown) {
            scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
        } else {
            pendingHighlightAfterLayout = true
        }
    }

    /**
     * Finalizes any active IME composing spans in place without losing typed characters and
     * synchronizes the IME automaton only when a composing span was actually active.
     */
    fun commitComposingText() {
        editText.text?.let(::finalizeComposingIfActive)
    }

    /**
     * Applies a quick-formatting [action] around the current caret or selection as an atomic
     * `O(changed)` edit with `allowCoalesce = false` so Rust Undo treats it as a discrete step.
     */
    fun applyQuickFormat(action: MarkdownFormatAction): Boolean {
        if (!isDocumentBound || readOnlyState) return false
        cancelActivePinchPreview()
        val editable = editText.text ?: return false
        finalizeComposingIfActive(editable)

        val selStart = editText.selectionStart.coerceAtLeast(0).coerceAtMost(editable.length)
        val selEnd = editText.selectionEnd.coerceAtLeast(0).coerceAtMost(editable.length)
        val edit = MarkdownQuickFormat.apply(editable, selStart, selEnd, action)
        val beforeLen = edit.replaceEndUtf16 - edit.replaceStartUtf16
        if (beforeLen == 0 && edit.replacement.isEmpty()) return false

        val clampedStart: Int
        val clampedEnd: Int
        suppressTextCallbacks = true
        try {
            editable.replace(edit.replaceStartUtf16, edit.replaceEndUtf16, edit.replacement)
            if (edit.replaceStartUtf16 + beforeLen <= lineIndex.textLengthUtf16) {
                lineIndex.applyEdit(edit.replaceStartUtf16, beforeLen, edit.replacement)
            } else {
                lineIndex.reset(editable)
            }
            if (lineIndex.textLengthUtf16 != editable.length) {
                lineIndex.reset(editable)
            }
            clampedStart = edit.newSelectionStartUtf16.coerceIn(0, editable.length)
            clampedEnd = edit.newSelectionEndUtf16.coerceIn(clampedStart, editable.length)
            editText.setSelection(clampedStart, clampedEnd)
        } finally {
            suppressTextCallbacks = false
        }

        bufferVersion += 1L
        clearFailedHighlightKey()
        callbacks.onDocumentEdited(
            startUtf16 = edit.replaceStartUtf16,
            beforeLenUtf16 = beforeLen,
            inserted = edit.replacement,
            allowCoalesce = false
        )
        callbacks.onSelectionChanged(clampedStart, clampedEnd)
        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
        return true
    }

    /**
     * Updates editor contents after a Rust-driven Undo/Redo operation using a surrogate-safe
     * minimal diff so surrounding `EditorTokenSpan`s and scroll position remain rock-steady,
     * restoring [cursorUtf16] and refreshing viewport syntax highlights immediately.
     */
    fun replaceFullTextFromSession(text: String, cursorUtf16: Int) {
        if (!isDocumentBound) return
        cancelActivePinchPreview()
        val clampedCursor: Int
        suppressTextCallbacks = true
        try {
            val editable = editText.text
            if (editable != null) {
                finalizeComposingIfActive(editable)
                val diff = EditorTextDiff.computeMinimalDiff(editable, text)
                if (!diff.isNoOp) {
                    val beforeLen = diff.oldEndUtf16 - diff.startUtf16
                    editable.replace(diff.startUtf16, diff.oldEndUtf16, diff.replacement)
                    if (diff.startUtf16 + beforeLen <= lineIndex.textLengthUtf16) {
                        lineIndex.applyEdit(diff.startUtf16, beforeLen, diff.replacement)
                    } else {
                        lineIndex.reset(editable)
                    }
                    if (lineIndex.textLengthUtf16 != editable.length) {
                        lineIndex.reset(editable)
                    }
                }
            } else {
                attachedSpans.clear()
                editText.setText(text)
                lineIndex.reset(text)
            }
            val safeLen = editText.text?.length ?: text.length
            clampedCursor = EditorTextDiff.clampOffsetToCharBoundary(
                text = editText.text ?: text,
                offset = cursorUtf16.coerceIn(0, safeLen),
                roundUp = false
            )
            editText.setSelection(clampedCursor)
        } finally {
            suppressTextCallbacks = false
        }

        bufferVersion += 1L
        highlightedVersion = -1L
        clearFailedHighlightKey()
        callbacks.onSelectionChanged(clampedCursor, clampedCursor)
        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
    }

    private fun finalizeComposingIfActive(editable: Editable) {
        if (BaseInputConnection.getComposingSpanStart(editable) >= 0) {
            BaseInputConnection.removeComposingSpans(editable)
            inputMethodManager?.restartInput(editText)
        }
    }

    /**
     * Releases the active document session reference and clears all spans and background work.
     */
    fun clearDocument() {
        cancelActivePinchPreview()
        cancelPendingScroll()
        resetHighlightRunner()
        activeSession = null
        isDocumentBound = false
        pendingHighlightAfterLayout = false
        highlightedRange = IntRange.EMPTY
        highlightedVersion = -1L
        bufferVersion += 1L

        suppressTextCallbacks = true
        try {
            clearAttachedSpans(editText.text)
            editText.setText("")
            lineIndex.reset("")
        } finally {
            suppressTextCallbacks = false
        }
        scrollView.scrollTo(0, 0)
    }

    /**
     * Updates the editor typographic zoom scale while preserving the current [ScrollAnchor].
     */
    fun setZoom(zoom: ZoomState, showBadge: Boolean = false) {
        cancelActivePinchPreview()
        val normalized = ZoomState(zoom.clampedScale)
        val previous = committedZoom
        if (!PinchZoomStateMachine.shouldCommitReflow(previous, normalized)) {
            if (showBadge) {
                showZoomBadge(normalized, announce = true)
                scheduleZoomBadgeAutoHide()
            }
            return
        }

        val pending = pendingAnchorRestore
        val anchor = pending?.anchor ?: captureScrollAnchor()
        val focalY = pending?.focalViewportY ?: 0f

        committedZoom = normalized
        scrollView.suppressChildRectRequests = true
        editText.setTextSize(TypedValue.COMPLEX_UNIT_SP, EditorTypography.textSizeSp(normalized))

        if (anchor != null && isDocumentBound) {
            scrollToAnchorInternal(
                anchor = anchor,
                focalViewportY = focalY,
                alignCursor = false
            )
        } else {
            scrollView.suppressChildRectRequests = false
        }

        if (isDocumentBound) {
            highlightedRange = IntRange.EMPTY
            clearFailedHighlightKey()
            scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
        }
        if (showBadge) {
            showZoomBadge(normalized, announce = true)
            scheduleZoomBadgeAutoHide()
        }
    }

    /**
     * Updates editor font family ([typeface]) and editorial column measure ([columnWidth]) while
     * preserving the current [ScrollAnchor].
     */
    fun setDisplayPreferences(typeface: EditorTypeface, columnWidth: ColumnWidthPreference) {
        if (this.editorTypeface == typeface && this.columnWidth == columnWidth) return
        cancelActivePinchPreview()
        val pending = pendingAnchorRestore
        val anchor = pending?.anchor ?: captureScrollAnchor()
        val focalY = pending?.focalViewportY ?: 0f

        this.editorTypeface = typeface
        this.columnWidth = columnWidth
        scrollView.suppressChildRectRequests = true
        editText.typeface = when (typeface) {
            EditorTypeface.SANS -> Typeface.SANS_SERIF
            EditorTypeface.MONOSPACE -> Typeface.MONOSPACE
        }
        if (scrollView.width > 0) {
            applyEditorHorizontalPadding(scrollView.width)
        } else {
            editText.requestLayout()
        }

        if (anchor != null && isDocumentBound) {
            scrollToAnchorInternal(
                anchor = anchor,
                focalViewportY = focalY,
                alignCursor = false
            )
        } else {
            scrollView.suppressChildRectRequests = false
        }

        if (isDocumentBound) {
            highlightedRange = IntRange.EMPTY
            clearFailedHighlightKey()
            scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
        }
    }

    /**
     * Resets zoom directly to `100%` (`ZoomState.DEFAULT_SCALE`) in one tap while preserving
     * scroll position and notifying [EditorCallbacks.onZoomChanged].
     */
    fun resetZoom() {
        val defaultZoom = ZoomState(ZoomState.DEFAULT_SCALE)
        val changed = PinchZoomStateMachine.shouldCommitReflow(committedZoom, defaultZoom)
        setZoom(defaultZoom, showBadge = true)
        if (changed) {
            callbacks.onZoomChanged(defaultZoom)
        }
    }

    /**
     * Cancels active pinch preview, halts any fling momentum, finalizes IME composing spans
     * without dropping typed characters, and clears editor focus before leaving Editing mode.
     *
     * Callers should set `FOCUS_BLOCK_DESCENDANTS` on the host container immediately prior so
     * `ViewRootImpl.rootViewRequestFocus()` cannot bounce focus back onto `editText`.
     */
    fun prepareForModeExit() {
        cancelActivePinchPreview()
        scrollView.smoothScrollBy(0, 0)
        editText.text?.let { BaseInputConnection.removeComposingSpans(it) }
        if (editText.hasFocus()) {
            editText.clearFocus()
        }
    }

    /**
     * Captures the editor's current source-level [ScrollAnchor] from the topmost visible logical
     * line, or returns `null` if no document is bound and laid out yet.
     */
    fun captureScrollAnchor(): ScrollAnchor? {
        if (!isDocumentBound) return null
        val pending = pendingAnchorRestore
        if (pending != null) return pending.anchor
        return captureFocalAnchorAtViewportY(0f)?.anchor
    }

    /**
     * Restores an exact [ScrollAnchor] position (including intra-line fractional scroll offset).
     * When [alignCursorIfNeeded] is `true`, moves the caret to the start of the anchored line
     * without letting Android auto-scroll away from [anchor].
     */
    fun scrollToAnchor(anchor: ScrollAnchor, alignCursorIfNeeded: Boolean = false) {
        if (!isDocumentBound) return
        scrollToAnchorInternal(
            anchor = anchor,
            focalViewportY = 0f,
            alignCursor = alignCursorIfNeeded
        )
    }

    /**
     * Requests immediate viewport syntax refresh (for example, when switching back to Editing mode).
     */
    fun requestViewportHighlightNow() {
        if (!isDocumentBound) return
        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false)
    }

    /**
     * Cancels all pending coroutines, view listeners, and animations during host teardown.
     */
    fun dispose() {
        cancelActivePinchPreview()
        cancelPendingScroll()
        cancelBadgeHideCallbacks()
        resetHighlightRunner()
        isDocumentBound = false
        activeSession = null
        attachedSpans.clear()
    }

    private fun attachPlainTextContentFilter() {
        ViewCompat.setOnReceiveContentListener(editText, PLAIN_TEXT_MIME_TYPES) { _, payload ->
            if (readOnlyState) {
                return@setOnReceiveContentListener null
            }
            val clip = payload.clip
            if (clip.itemCount <= 0) return@setOnReceiveContentListener payload
            val plain = StringBuilder()
            for (i in 0 until clip.itemCount) {
                val coerced = clip.getItemAt(i).coerceToText(context) ?: continue
                if (plain.isNotEmpty()) plain.append('\n')
                plain.append(coerced.toString())
            }
            val sanitizedClip = ClipData.newPlainText(clip.description.label, plain.toString())
            ContentInfoCompat.Builder(payload).setClip(sanitizedClip).build()
        }
    }

    private fun attachTextWatcher() {
        editText.addTextChangedListener(
            object : TextWatcher {
                private var pendingStart: Int = 0
                private var pendingBefore: Int = 0
                private var pendingAfter: Int = 0

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    if (suppressTextCallbacks) return
                    pendingStart = start
                    pendingBefore = count
                    pendingAfter = after
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(editable: Editable?) {
                    if (suppressTextCallbacks || editable == null || !isDocumentBound || readOnlyState) return
                    val endInserted = (pendingStart + pendingAfter).coerceAtMost(editable.length)
                    val safeStart = pendingStart.coerceIn(0, endInserted)
                    val inserted = editable.subSequence(safeStart, endInserted).toString()
                    if (pendingBefore == 0 && inserted.isEmpty()) return

                    stripForeignSpans(editable, safeStart, endInserted)

                    if (safeStart + pendingBefore <= lineIndex.textLengthUtf16) {
                        lineIndex.applyEdit(safeStart, pendingBefore, inserted)
                    } else {
                        lineIndex.reset(editable)
                    }
                    if (lineIndex.textLengthUtf16 != editable.length) {
                        lineIndex.reset(editable)
                    }

                    bufferVersion += 1L
                    clearFailedHighlightKey()
                    callbacks.onDocumentEdited(safeStart, pendingBefore, inserted, allowCoalesce = true)
                    scheduleViewportHighlight(debounceMs = EDIT_HIGHLIGHT_DEBOUNCE_MS, forceRefresh = true)
                }
            }
        )
    }

    private fun stripForeignSpans(editable: Editable, start: Int, end: Int) {
        if (end <= start) return
        val spans = editable.getSpans(start, end, Any::class.java)
        for (span in spans) {
            if (span is EditorTokenSpan || span is SuggestionSpan || span is NoCopySpan) continue
            val flags = editable.getSpanFlags(span)
            if ((flags and Spanned.SPAN_COMPOSING) != 0) continue
            if (span is CharacterStyle || span is ParagraphStyle) {
                editable.removeSpan(span)
            }
        }
    }

    /**
     * Must only be called while [suppressTextCallbacks] is `true`, because AOSP
     * `TextView.setTextIsSelectable(true)` synchronously invokes `setText(mText, SPANNABLE)`.
     */
    private fun applyReadOnlyMode(readOnly: Boolean) {
        readOnlyState = readOnly
        if (readOnly) {
            editText.keyListener = null
            editText.showSoftInputOnFocus = false
            editText.setTextIsSelectable(true)
            ViewCompat.setStateDescription(editText, context.getString(R.string.editor_readonly_state))
        } else {
            if (editText.isTextSelectable) {
                editText.setTextIsSelectable(false)
            }
            // Assigning inputType restores both TextKeyListener and TYPE_TEXT_FLAG_MULTI_LINE.
            editText.inputType = EDITOR_INPUT_TYPE
            editText.movementMethod = ArrowKeyMovementMethod.getInstance()
            editText.showSoftInputOnFocus = true
            editText.isFocusable = true
            editText.isFocusableInTouchMode = true
            editText.isCursorVisible = true
            ViewCompat.setStateDescription(editText, null)
        }
    }

    private fun computeVisibleLogicalLines(): Pair<Int, Int>? {
        val layout = editText.layout ?: return null
        if (scrollView.height <= 0 || layout.lineCount <= 0) return null

        val paddingTop = editText.totalPaddingTop
        val contentTop = (scrollView.scrollY - paddingTop).coerceAtLeast(0)
        val contentBottom = (scrollView.scrollY + scrollView.height - paddingTop).coerceAtLeast(contentTop)
        val topVisual = layout.getLineForVertical(contentTop)
        val bottomVisual = layout.getLineForVertical(contentBottom)

        val topUtf16 = layout.getLineStart(topVisual)
        val bottomUtf16 = (layout.getLineEnd(bottomVisual) - 1).coerceAtLeast(topUtf16)
        val firstLogical = lineIndex.lineForUtf16(topUtf16)
        val lastLogical = lineIndex.lineForUtf16(bottomUtf16).coerceAtLeast(firstLogical)
        return firstLogical to lastLogical
    }

    private fun onViewportScrolled() {
        if (!isDocumentBound || pinchStateMachine.isActive) return
        val visible = computeVisibleLogicalLines() ?: return
        val (visFirst, visLast) = visible
        val needsRefresh = EditorViewportPlanner.shouldRefreshHighlight(
            firstVisibleLine = visFirst,
            lastVisibleLine = visLast,
            totalLineCount = lineIndex.lineCount,
            highlightedRange = highlightedRange,
            bufferVersion = bufferVersion,
            highlightedVersion = highlightedVersion
        )
        if (!needsRefresh) return

        val completelyOutside = highlightedRange.isEmpty() ||
            visLast < highlightedRange.first ||
            visFirst > highlightedRange.last
        val debounce = if (completelyOutside) 0L else SCROLL_HIGHLIGHT_DEBOUNCE_MS
        scheduleViewportHighlight(debounceMs = debounce, forceRefresh = false)
    }

    private fun scheduleViewportHighlight(debounceMs: Long, forceRefresh: Boolean) {
        if (!isDocumentBound) return
        if (activeSession == null) return

        val layout = editText.layout
        if (layout == null || !editText.isAttachedToWindow || scrollView.height <= 0) {
            pendingHighlightAfterLayout = true
            return
        }
        pendingHighlightAfterLayout = false

        // Single-flight coalescing: never cancel an in-flight native JNI call (which holds the Rust
        // highlighter mutex); instead flag a trailing rescan once the current call finishes.
        if (highlightJob?.isActive == true) {
            highlightRescanNeeded = true
            highlightRescanForce = highlightRescanForce || forceRefresh
            highlightRescanDebounceMs = minOf(highlightRescanDebounceMs, debounceMs)
            return
        }

        highlightJob = coroutineScope.launch {
            runCoalescedHighlightLoop(debounceMs, forceRefresh)
        }
    }

    private suspend fun runCoalescedHighlightLoop(initialDebounceMs: Long, initialForce: Boolean) {
        var nextDebounce = initialDebounceMs
        var nextForce = initialForce

        while (isDocumentBound) {
            highlightRescanNeeded = false
            highlightRescanForce = false
            highlightRescanDebounceMs = Long.MAX_VALUE

            if (nextDebounce > 0L) delay(nextDebounce)
            if (!isDocumentBound) break
            val session = activeSession ?: break

            val layout = editText.layout
            if (layout == null || !editText.isAttachedToWindow || scrollView.height <= 0) {
                pendingHighlightAfterLayout = true
                break
            }
            pendingHighlightAfterLayout = false

            val visible = computeVisibleLogicalLines() ?: break
            val (visFirst, visLast) = visible
            val shouldRun = nextForce || EditorViewportPlanner.shouldRefreshHighlight(
                firstVisibleLine = visFirst,
                lastVisibleLine = visLast,
                totalLineCount = lineIndex.lineCount,
                highlightedRange = highlightedRange,
                bufferVersion = bufferVersion,
                highlightedVersion = highlightedVersion
            )
            if (!shouldRun) {
                if (highlightRescanNeeded) {
                    nextDebounce = highlightRescanDebounceMs.coerceAtMost(EDIT_HIGHLIGHT_DEBOUNCE_MS)
                    nextForce = highlightRescanForce
                    continue
                }
                break
            }

            val window = EditorViewportPlanner.computeHighlightWindow(
                firstVisibleLine = visFirst,
                lastVisibleLine = visLast,
                totalLineCount = lineIndex.lineCount
            )
            if (window.isEmpty()) break

            val reqVersion = bufferVersion
            val reqStart = window.first
            val reqCount = window.last - window.first + 1
            if (failedHighlightVersion == reqVersion &&
                failedHighlightStart == reqStart &&
                failedHighlightCount == reqCount
            ) {
                if (highlightRescanNeeded) {
                    nextDebounce = highlightRescanDebounceMs.coerceAtMost(EDIT_HIGHLIGHT_DEBOUNCE_MS)
                    nextForce = highlightRescanForce
                    continue
                }
                break
            }

            val spansByLine = withContext(Dispatchers.Default) {
                fetchViewportHighlightsSafe(session, reqStart, reqCount)
            }
            if (!isDocumentBound || activeSession !== session) break

            if (spansByLine == null) {
                if (reqVersion == bufferVersion) {
                    failedHighlightVersion = reqVersion
                    failedHighlightStart = reqStart
                    failedHighlightCount = reqCount
                }
            } else if (reqVersion == bufferVersion) {
                clearFailedHighlightKey()
                applyViewportHighlights(
                    windowStartLine = reqStart,
                    viewportLineSpans = spansByLine,
                    appliedVersion = reqVersion
                )
            }

            if (highlightRescanNeeded || reqVersion != bufferVersion) {
                nextDebounce = if (highlightRescanNeeded) {
                    highlightRescanDebounceMs.coerceAtMost(EDIT_HIGHLIGHT_DEBOUNCE_MS)
                } else {
                    EDIT_HIGHLIGHT_DEBOUNCE_MS
                }
                nextForce = highlightRescanForce || (reqVersion != bufferVersion)
            } else {
                break
            }
        }
    }

    private fun resetHighlightRunner() {
        highlightJob?.cancel()
        highlightJob = null
        highlightRescanNeeded = false
        highlightRescanForce = false
        highlightRescanDebounceMs = Long.MAX_VALUE
        clearFailedHighlightKey()
    }

    private fun clearFailedHighlightKey() {
        failedHighlightVersion = -1L
        failedHighlightStart = -1
        failedHighlightCount = -1
    }

    private fun fetchViewportHighlightsSafe(
        session: DocumentSession,
        startLine: Int,
        count: Int
    ): List<List<HighlightSpan>>? = try {
        session.highlightViewport(startLine, count)
    } catch (_: UnsatisfiedLinkError) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun applyViewportHighlights(
        windowStartLine: Int,
        viewportLineSpans: List<List<HighlightSpan>>,
        appliedVersion: Long
    ) {
        val editable = editText.text ?: return
        if (lineIndex.textLengthUtf16 != editable.length) {
            lineIndex.reset(editable)
        }

        val desired = EditorViewportPlanner.projectToAbsoluteSpans(
            windowStartLine = windowStartLine,
            viewportLineSpans = viewportLineSpans,
            lineIndex = lineIndex,
            textLengthUtf16 = editable.length
        )

        val liveCurrent = ArrayList<AbsoluteHighlightSpan?>(attachedSpans.size)
        for (span in attachedSpans) {
            val s = editable.getSpanStart(span)
            val e = editable.getSpanEnd(span)
            if (s >= 0 && e > s && e <= editable.length) {
                liveCurrent.add(AbsoluteHighlightSpan(s, e, span.kind))
            } else {
                liveCurrent.add(null)
            }
        }

        val diff = EditorViewportPlanner.diffSpans(liveCurrent, desired)
        if (diff.removeIndices.isNotEmpty()) {
            // Remove highest indices first so ArrayList compaction never shifts pending indices.
            for (i in diff.removeIndices.lastIndex downTo 0) {
                val removeIdx = diff.removeIndices[i]
                val oldSpan = attachedSpans.removeAt(removeIdx)
                editable.removeSpan(oldSpan)
            }
        }

        for (target in diff.toAdd) {
            val span = EditorTokenSpan(target.kind, palette)
            editable.setSpan(span, target.startUtf16, target.endUtf16, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            attachedSpans.add(span)
        }

        highlightedVersion = appliedVersion
        highlightedRange = if (viewportLineSpans.isEmpty()) {
            IntRange.EMPTY
        } else {
            windowStartLine..(windowStartLine + viewportLineSpans.size - 1)
        }
    }

    private fun clearAttachedSpans(editable: Editable?) {
        if (editable != null) {
            for (span in attachedSpans) {
                editable.removeSpan(span)
            }
        }
        attachedSpans.clear()
    }

    private fun captureFocalAnchorAtViewportY(focalY: Float): FocalAnchor? {
        val layout = editText.layout ?: return null
        if (!isDocumentBound || layout.lineCount <= 0) return null

        val paddingTop = editText.totalPaddingTop
        val safeFocalY = focalY.coerceIn(0f, scrollView.height.toFloat().coerceAtLeast(0f))
        val focalContentY = (scrollView.scrollY.toFloat() + safeFocalY - paddingTop.toFloat())
            .coerceAtLeast(0f)
            .toInt()
        val visualLine = layout.getLineForVertical(focalContentY)
        val utf16Offset = layout.getLineStart(visualLine)
        val logicalLine = lineIndex.lineForUtf16(utf16Offset)
        val (lineTopPx, lineBottomPx) = logicalLineVerticalBoundsPx(layout, logicalLine)

        val anchor = EditorScrollMath.captureFocalAnchor(
            scrollY = scrollView.scrollY,
            paddingTopPx = paddingTop,
            focalViewportYPx = safeFocalY,
            logicalLineIndex = logicalLine,
            logicalLineTopPx = lineTopPx,
            logicalLineBottomPx = lineBottomPx
        )
        return FocalAnchor(anchor = anchor, focalViewportY = safeFocalY, alignCursor = false)
    }

    private fun logicalLineVerticalBoundsPx(layout: android.text.Layout, logicalLine: Int): Pair<Int, Int> {
        val textLen = editText.text?.length ?: 0
        val lineStart = lineIndex.lineStartUtf16(logicalLine).coerceIn(0, textLen)
        val lineEnd = lineIndex.lineEndContentUtf16(logicalLine).coerceIn(lineStart, textLen)
        val topVisual = layout.getLineForOffset(lineStart)
        val bottomVisual = layout.getLineForOffset(lineEnd)
        return layout.getLineTop(topVisual) to layout.getLineBottom(bottomVisual)
    }

    private fun scrollToAnchorInternal(anchor: ScrollAnchor, focalViewportY: Float, alignCursor: Boolean) {
        cancelPendingScroll()
        pendingAnchorRestore = FocalAnchor(anchor, focalViewportY, alignCursor)
        scrollView.suppressChildRectRequests = true

        if (alignCursor) {
            val textLen = editText.text?.length ?: 0
            val rawSelStart = editText.selectionStart
            val currentCursorLine = if (rawSelStart >= 0) lineIndex.lineForUtf16(rawSelStart) else -1
            val visibleSpan = computeVisibleLogicalLines()?.let { (first, last) ->
                (last - first).coerceAtLeast(EditorScrollMath.PRESERVE_CURSOR_WINDOW_LINES)
            } ?: EditorScrollMath.PRESERVE_CURSOR_WINDOW_LINES
            if (EditorScrollMath.shouldRepositionCursorForAnchor(
                    currentCursorLine = currentCursorLine,
                    anchorLine = anchor.lineIndex,
                    hasValidSelection = rawSelStart >= 0 && editText.selectionEnd == rawSelStart,
                    visibleLineSpan = visibleSpan
                )
            ) {
                val offset = lineIndex.lineStartUtf16(anchor.lineIndex).coerceIn(0, textLen)
                editText.setSelection(offset)
            }
        }

        val isReadyForPreDraw = scrollView.isAttachedToWindow &&
            scrollView.isShown &&
            scrollView.width > 0 &&
            scrollView.height > 0

        if (isReadyForPreDraw) {
            applyExactScrollToAnchor(anchor, focalViewportY)
            var remainingPasses = MAX_PRE_DRAW_PASSES
            val listener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (remainingPasses <= 0 || !isDocumentBound) {
                        finishAnchorRestore(this)
                        return true
                    }
                    remainingPasses -= 1
                    val adjusted = applyExactScrollToAnchor(anchor, focalViewportY)
                    if (adjusted && remainingPasses > 0) {
                        return false
                    }
                    finishAnchorRestore(this)
                    return !adjusted
                }
            }
            pendingPreDrawListener = listener
            scrollView.viewTreeObserver.addOnPreDrawListener(listener)
        } else {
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
                    if (!v.isShown || v.width <= 0 || v.height <= 0 || editText.layout == null) return
                    removeLayoutChangeListener(this)
                    if (isDocumentBound) {
                        applyExactScrollToAnchor(anchor, focalViewportY)
                        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false)
                    }
                    pendingAnchorRestore = null
                    scrollView.suppressChildRectRequests = false
                }
            }
            pendingLayoutChangeListener = layoutListener
            scrollView.addOnLayoutChangeListener(layoutListener)
            // Guarantee a layout pass when becoming visible even if cached MeasureSpecs match.
            scrollView.requestLayout()
        }
    }

    private fun finishAnchorRestore(listener: ViewTreeObserver.OnPreDrawListener) {
        removePreDrawListener(listener)
        pendingAnchorRestore = null
        scrollView.suppressChildRectRequests = false
        if (isDocumentBound) {
            scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false)
        }
    }

    private fun applyExactScrollToAnchor(anchor: ScrollAnchor, focalViewportY: Float): Boolean {
        val layout = editText.layout ?: return false
        if (layout.lineCount <= 0 || scrollView.height <= 0) return false

        val logicalLine = anchor.lineIndex.coerceIn(0, lineIndex.lineCount - 1)
        val (lineTopPx, lineBottomPx) = logicalLineVerticalBoundsPx(layout, logicalLine)
        val maxScrollY = (editText.height - scrollView.height).coerceAtLeast(0)
        val targetScrollY = EditorScrollMath.computeTargetScrollY(
            anchor = anchor,
            paddingTopPx = editText.totalPaddingTop,
            logicalLineTopPx = lineTopPx,
            logicalLineBottomPx = lineBottomPx,
            maxScrollY = maxScrollY,
            focalViewportYPx = focalViewportY
        )

        if (abs(scrollView.scrollY - targetScrollY) > PRE_DRAW_TOLERANCE_PX) {
            scrollView.scrollTo(0, targetScrollY)
            return true
        }
        return false
    }

    private fun removePreDrawListener(listener: ViewTreeObserver.OnPreDrawListener) {
        if (pendingPreDrawListener === listener) {
            pendingPreDrawListener = null
        }
        val vto = scrollView.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun removeLayoutChangeListener(listener: View.OnLayoutChangeListener) {
        if (pendingLayoutChangeListener === listener) {
            pendingLayoutChangeListener = null
        }
        scrollView.removeOnLayoutChangeListener(listener)
    }

    private fun cancelPendingScroll() {
        pendingPreDrawListener?.let { removePreDrawListener(it) }
        pendingLayoutChangeListener?.let { removeLayoutChangeListener(it) }
        scrollView.suppressChildRectRequests = false
    }

    private fun cancelActivePinchPreview() {
        val wasActive = pinchStateMachine.isActive
        if (wasActive) {
            pinchStateMachine.onGestureCancel()
        }
        activeFocalAnchor = null
        resetPreviewTransform()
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

    private fun resetPreviewTransform() {
        if (scrollView.scaleX != 1f) scrollView.scaleX = 1f
        if (scrollView.scaleY != 1f) scrollView.scaleY = 1f
        if (scrollView.translationX != 0f) scrollView.translationX = 0f
        if (scrollView.translationY != 0f) scrollView.translationY = 0f
    }

    private fun showZoomBadge(zoom: ZoomState, announce: Boolean) {
        cancelBadgeHideCallbacks()
        val pct = zoom.toPercent()
        val canReset = pct != DEFAULT_ZOOM_PERCENT
        zoomBadgeText.text = context.getString(R.string.editor_zoom_percent, pct)
        zoomBadgeHitTarget.isClickable = canReset
        zoomBadgeHitTarget.isFocusable = canReset
        zoomBadgeHitTarget.contentDescription = if (canReset) {
            context.getString(R.string.editor_zoom_reset_cd, pct)
        } else {
            context.getString(R.string.editor_zoom_default_cd, pct)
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

    @SuppressLint("ViewConstructor")
    private inner class EditorScrollView(context: Context) : ScrollView(context) {
        var suppressChildRectRequests: Boolean = false

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (t != oldt) {
                onViewportScrolled()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && w != oldw) {
                applyEditorHorizontalPadding(w)
            }
            if (isDocumentBound && (h > oldh || w != oldw)) {
                post { onViewportScrolled() }
            }
        }

        override fun requestChildRectangleOnScreen(child: View, rectangle: Rect?, immediate: Boolean): Boolean {
            if (suppressChildRectRequests || pinchStateMachine.isActive) {
                return false
            }
            return super.requestChildRectangleOnScreen(child, rectangle, immediate)
        }
    }

    private fun applyEditorHorizontalPadding(viewportWidthPx: Int) {
        val hPad = EditorTypography.computeHorizontalPaddingPx(
            viewportWidthPx = viewportWidthPx,
            density = palette.density,
            maxMeasureDp = columnWidth.maxMeasureDp
        )
        if (editText.paddingLeft != hPad || editText.paddingRight != hPad) {
            editText.setPadding(hPad, editText.paddingTop, hPad, editText.paddingBottom)
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class EditorEditText(context: Context) : AppCompatEditText(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val specWidth = MeasureSpec.getSize(widthMeasureSpec)
            if (specWidth > 0) {
                val hPad = EditorTypography.computeHorizontalPaddingPx(
                    viewportWidthPx = specWidth,
                    density = palette.density,
                    maxMeasureDp = columnWidth.maxMeasureDp
                )
                if (paddingLeft != hPad || paddingRight != hPad) {
                    setPadding(hPad, paddingTop, hPad, paddingBottom)
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (pendingHighlightAfterLayout && layout != null && isDocumentBound) {
                pendingHighlightAfterLayout = false
                post { scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false) }
            }
        }

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            if (isDocumentBound && !suppressTextCallbacks) {
                callbacks.onSelectionChanged(selStart.coerceAtLeast(0), selEnd.coerceAtLeast(0))
            }
        }

        override fun onKeyShortcut(keyCode: Int, event: KeyEvent?): Boolean {
            if (isDocumentBound && !readOnlyState && event != null) {
                when (keyCode) {
                    KeyEvent.KEYCODE_Z -> {
                        if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                            callbacks.onUndoRequested()
                            return true
                        }
                        if (event.hasModifiers(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)) {
                            callbacks.onRedoRequested()
                            return true
                        }
                    }

                    KeyEvent.KEYCODE_Y -> {
                        if (event.hasModifiers(KeyEvent.META_CTRL_ON)) {
                            callbacks.onRedoRequested()
                            return true
                        }
                    }
                }
            }
            return super.onKeyShortcut(keyCode, event)
        }

        override fun onTextContextMenuItem(id: Int): Boolean {
            // Route context-menu Undo/Redo to Rust DocumentSession so AOSP Editor.UndoManager
            // can never mutate Editable out of sync with the Rust Rope history stacks.
            if (!readOnlyState && isDocumentBound) {
                if (id == android.R.id.undo) {
                    callbacks.onUndoRequested()
                    return true
                }
                if (id == android.R.id.redo) {
                    callbacks.onRedoRequested()
                    return true
                }
            }
            // Strip foreign rich HTML spans when pasting from browsers or messengers into Markdown.
            val safeId = if (id == android.R.id.paste && !readOnlyState) {
                android.R.id.pasteAsPlainText
            } else {
                id
            }
            return super.onTextContextMenuItem(safeId)
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class EditorPinchContainer(context: Context) : FrameLayout(context) {
        private var interceptingPinch: Boolean = false
        private var touchStartedOnBadge: Boolean = false

        private val scaleGestureDetector: ScaleGestureDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (!isDocumentBound || scrollView.width <= 0 || scrollView.height <= 0 ||
                        editText.layout == null
                    ) {
                        return false
                    }
                    val pivotX = scrollView.width / 2f
                    val pivotY = detector.focusY.coerceIn(0f, scrollView.height.toFloat())

                    cancelPendingScroll()
                    pendingAnchorRestore = null
                    activeFocalAnchor = captureFocalAnchorAtViewportY(pivotY)

                    scrollView.pivotX = pivotX
                    scrollView.pivotY = pivotY
                    val initialFrame = pinchStateMachine.onGestureStart(committedZoom)
                    showZoomBadge(initialFrame.targetZoom, announce = false)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!pinchStateMachine.isActive) return false
                    val frame = pinchStateMachine.onScaleFactor(detector.scaleFactor)
                    scrollView.scaleX = frame.visualScaleRatio
                    scrollView.scaleY = frame.visualScaleRatio
                    showZoomBadge(frame.targetZoom, announce = false)
                    if (frame.triggerHaptic) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (!pinchStateMachine.isActive) return
                    val previousZoom = committedZoom
                    val targetZoom = pinchStateMachine.onGestureEnd()
                    val focal = activeFocalAnchor
                    activeFocalAnchor = null

                    resetPreviewTransform()

                    if (PinchZoomStateMachine.shouldCommitReflow(previousZoom, targetZoom)) {
                        committedZoom = targetZoom
                        scrollView.suppressChildRectRequests = true
                        editText.setTextSize(TypedValue.COMPLEX_UNIT_SP, EditorTypography.textSizeSp(targetZoom))
                        if (focal != null && isDocumentBound) {
                            scrollToAnchorInternal(
                                anchor = focal.anchor,
                                focalViewportY = focal.focalViewportY,
                                alignCursor = false
                            )
                        } else {
                            scrollView.suppressChildRectRequests = false
                        }
                        highlightedRange = IntRange.EMPTY
                        clearFailedHighlightKey()
                        scheduleViewportHighlight(debounceMs = 0L, forceRefresh = true)
                        showZoomBadge(targetZoom, announce = true)
                        callbacks.onZoomChanged(targetZoom)
                    }
                    scheduleZoomBadgeAutoHide()
                }
            }
        ).apply {
            isQuickScaleEnabled = false
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val action = ev.actionMasked

            // Abort any active pinch preview BEFORE ScaleGestureDetector sees ACTION_CANCEL / disrupted ACTION_DOWN.
            if ((action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_DOWN) &&
                pinchStateMachine.isActive
            ) {
                cancelActivePinchPreview()
            }

            if (action == MotionEvent.ACTION_DOWN) {
                interceptingPinch = false
                touchStartedOnBadge = isEventOnVisibleBadge(ev)
                if (touchStartedOnBadge) {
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

            val shouldFeedDetector = isDocumentBound ||
                interceptingPinch ||
                scaleGestureDetector.isInProgress
            if (shouldFeedDetector) {
                if (action == MotionEvent.ACTION_POINTER_DOWN &&
                    ev.pointerCount >= 2 &&
                    !interceptingPinch &&
                    isDocumentBound
                ) {
                    interceptingPinch = true
                    cancelScrollViewTouch(ev)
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

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isDocumentBound && pendingHighlightAfterLayout) {
                scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false)
            }
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE || !isShown) {
                interceptingPinch = false
                touchStartedOnBadge = false
                cancelActivePinchPreview()
                return
            }
            if (!isDocumentBound) return
            val pending = pendingAnchorRestore
            if (pending != null &&
                scrollView.isAttachedToWindow &&
                scrollView.width > 0 &&
                scrollView.height > 0 &&
                editText.layout != null
            ) {
                scrollToAnchorInternal(pending.anchor, pending.focalViewportY, pending.alignCursor)
            } else if (pendingHighlightAfterLayout) {
                post { scheduleViewportHighlight(debounceMs = 0L, forceRefresh = false) }
            }
        }

        override fun onDetachedFromWindow() {
            interceptingPinch = false
            touchStartedOnBadge = false
            cancelActivePinchPreview()
            cancelPendingScroll()
            cancelBadgeHideCallbacks()
            resetHighlightRunner()
            if (isDocumentBound) {
                pendingHighlightAfterLayout = true
            }
            super.onDetachedFromWindow()
        }

        private fun isEventOnVisibleBadge(ev: MotionEvent): Boolean {
            if (zoomBadgeHitTarget.visibility != View.VISIBLE || !zoomBadgeHitTarget.isClickable) return false
            val x = ev.x
            val y = ev.y
            return x >= zoomBadgeHitTarget.left &&
                x <= zoomBadgeHitTarget.right &&
                y >= zoomBadgeHitTarget.top &&
                y <= zoomBadgeHitTarget.bottom
        }

        private fun cancelScrollViewTouch(source: MotionEvent) {
            val cancelEvent = MotionEvent.obtain(source).apply {
                action = MotionEvent.ACTION_CANCEL
            }
            try {
                super.dispatchTouchEvent(cancelEvent)
            } finally {
                cancelEvent.recycle()
            }
        }
    }

    companion object {
        private const val EDITOR_INPUT_TYPE: Int = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        private val PLAIN_TEXT_MIME_TYPES: Array<String> = arrayOf("text/*")
        private const val DEFAULT_ZOOM_PERCENT: Int = 100
        private const val BADGE_TEXT_SP: Float = 13f
        private const val BADGE_FADE_OUT_MS: Long = 160L
        private const val EDIT_HIGHLIGHT_DEBOUNCE_MS: Long = 24L
        private const val SCROLL_HIGHLIGHT_DEBOUNCE_MS: Long = 16L
        private const val PRE_DRAW_TOLERANCE_PX: Int = 2
        private const val MAX_PRE_DRAW_PASSES: Int = 2
    }
}
