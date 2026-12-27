package app.linum.feature.reader

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState

/**
 * Synchronous virtualized [RecyclerView.Adapter] binding [RenderBlock] entries to dedicated
 * `StaticLayout` Canvas views with zero WebView overhead, instant viewport zoom reflow,
 * in-place task checkbox updates, one-tap code copying, and lazy visible-block search highlights.
 */
internal class ReaderBlockAdapter(
    private val palette: ReaderThemePalette,
    private val onLinkTapped: (String) -> Unit,
    private val onTaskToggled: (blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) -> Unit,
    private val onCopyCode: (String) -> Boolean,
    private val onCopyLatex: (String) -> Boolean
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val blocks: ArrayList<RenderBlock> = ArrayList()

    var currentZoom: ZoomState = ZoomState()
        private set

    var searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
        private set

    var isReadOnly: Boolean = false
        private set

    var readerTypeface: ReaderTypeface = ReaderTypeface.SANS
        private set

    var columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
        private set

    @SuppressLint("NotifyDataSetChanged") // Synchronous commit avoids async DiffUtil desync with itemAnimator = null.
    fun submitBlocks(nextBlocks: List<RenderBlock>, readOnly: Boolean) {
        blocks.clear()
        blocks.addAll(nextBlocks)
        isReadOnly = readOnly
        searchHighlight = ReaderSearchHighlight.EMPTY
        notifyDataSetChanged()
    }

    fun updateBlockAt(position: Int, updatedBlock: RenderBlock) {
        if (position !in blocks.indices) return
        blocks[position] = updatedBlock
        notifyItemChanged(position, PAYLOAD_TASK_TOGGLE)
    }

    fun updateZoom(nextZoom: ZoomState) {
        if (currentZoom == nextZoom) return
        currentZoom = nextZoom
        if (blocks.isNotEmpty()) {
            notifyItemRangeChanged(0, blocks.size, PAYLOAD_ZOOM)
        }
    }

    fun updateDisplayPreferences(nextTypeface: ReaderTypeface, nextColumnWidth: ColumnWidthPreference): Boolean {
        if (readerTypeface == nextTypeface && columnWidth == nextColumnWidth) return false
        readerTypeface = nextTypeface
        columnWidth = nextColumnWidth
        if (blocks.isNotEmpty()) {
            notifyItemRangeChanged(0, blocks.size, PAYLOAD_DISPLAY_PREFS)
        }
        return true
    }

    fun updateSearchHighlight(nextHighlight: ReaderSearchHighlight) {
        if (searchHighlight == nextHighlight) return
        val prev = searchHighlight
        searchHighlight = nextHighlight
        if (blocks.isEmpty()) return

        // Fast path: when query & case sensitivity are unchanged and only the active match block moved,
        // rebind just the old and new active blocks instead of invalidating the full visible range.
        if (prev.query == nextHighlight.query && prev.caseSensitive == nextHighlight.caseSensitive) {
            if (prev.activeBlockIndex in blocks.indices) {
                notifyItemChanged(prev.activeBlockIndex, PAYLOAD_SEARCH)
            }
            if (nextHighlight.activeBlockIndex in blocks.indices &&
                nextHighlight.activeBlockIndex != prev.activeBlockIndex
            ) {
                notifyItemChanged(nextHighlight.activeBlockIndex, PAYLOAD_SEARCH)
            }
        } else {
            notifyItemRangeChanged(0, blocks.size, PAYLOAD_SEARCH)
        }
    }

    fun blockAt(position: Int): RenderBlock? = blocks.getOrNull(position)

    override fun getItemCount(): Int = blocks.size

    override fun getItemViewType(position: Int): Int = when (blocks[position]) {
        is RenderBlock.Heading,
        is RenderBlock.Paragraph,
        is RenderBlock.BlockQuote,
        is RenderBlock.ListItem -> TYPE_TEXT_BLOCK

        is RenderBlock.CodeBlock -> TYPE_CODE_BLOCK

        is RenderBlock.ThematicBreak -> TYPE_THEMATIC_BREAK

        is RenderBlock.Table -> TYPE_TABLE_BLOCK

        is RenderBlock.MathBlock -> TYPE_MATH_BLOCK
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val lp = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return when (viewType) {
            TYPE_TEXT_BLOCK -> {
                val view = StaticTextBlockView(ctx, palette, onLinkTapped, onTaskToggled).apply { layoutParams = lp }
                TextBlockHolder(view)
            }

            TYPE_CODE_BLOCK -> {
                val view = CodeBlockView(ctx, palette, onCopyCode).apply { layoutParams = lp }
                CodeBlockHolder(view)
            }

            TYPE_THEMATIC_BREAK -> {
                val view = ThematicBreakView(ctx, palette).apply { layoutParams = lp }
                ThematicBreakHolder(view)
            }

            TYPE_TABLE_BLOCK -> {
                val view = TableBlockView(ctx, palette, onLinkTapped).apply { layoutParams = lp }
                TableBlockHolder(view)
            }

            TYPE_MATH_BLOCK -> {
                val view = MathBlockView(ctx, palette, onCopyLatex).apply { layoutParams = lp }
                MathBlockHolder(view)
            }

            else -> error("Unknown reader block viewType: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val block = blocks[position]
        val isActiveMatch = searchHighlight.isActive && position == searchHighlight.activeBlockIndex
        when (holder) {
            is TextBlockHolder -> holder.view.bind(
                blockIndex = position,
                block = block,
                zoom = currentZoom,
                searchHighlight = searchHighlight,
                isActiveMatchBlock = isActiveMatch,
                isReadOnly = isReadOnly,
                readerTypeface = readerTypeface,
                columnWidth = columnWidth
            )

            is CodeBlockHolder -> holder.view.bind(
                block = block as RenderBlock.CodeBlock,
                zoom = currentZoom,
                searchHighlight = searchHighlight,
                isActiveMatchBlock = isActiveMatch,
                columnWidth = columnWidth
            )

            is TableBlockHolder -> holder.view.bind(
                table = block as RenderBlock.Table,
                zoom = currentZoom,
                searchHighlight = searchHighlight,
                isActiveMatchBlock = isActiveMatch,
                readerTypeface = readerTypeface,
                columnWidth = columnWidth
            )

            is ThematicBreakHolder -> holder.view.bind(columnWidth)

            is MathBlockHolder -> holder.view.bind(
                block = block as RenderBlock.MathBlock,
                zoom = currentZoom,
                searchHighlight = searchHighlight,
                isActiveMatchBlock = isActiveMatch,
                columnWidth = columnWidth
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        onBindViewHolder(holder, position)
    }

    private class TextBlockHolder(val view: StaticTextBlockView) : RecyclerView.ViewHolder(view)
    private class CodeBlockHolder(val view: CodeBlockView) : RecyclerView.ViewHolder(view)
    private class TableBlockHolder(val view: TableBlockView) : RecyclerView.ViewHolder(view)
    private class ThematicBreakHolder(val view: ThematicBreakView) : RecyclerView.ViewHolder(view)
    private class MathBlockHolder(val view: MathBlockView) : RecyclerView.ViewHolder(view)

    companion object {
        private const val TYPE_TEXT_BLOCK = 1
        private const val TYPE_CODE_BLOCK = 2
        private const val TYPE_THEMATIC_BREAK = 3
        private const val TYPE_TABLE_BLOCK = 4
        private const val TYPE_MATH_BLOCK = 5
        private const val PAYLOAD_ZOOM = "zoom"
        private const val PAYLOAD_DISPLAY_PREFS = "display_prefs"
        private const val PAYLOAD_SEARCH = "search"
        private const val PAYLOAD_TASK_TOGGLE = "task_toggle"
    }
}
