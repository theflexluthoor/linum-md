package app.linum.feature.reader

import android.annotation.SuppressLint
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState

/**
 * Synchronous virtualized [RecyclerView.Adapter] binding [RenderBlock] entries to dedicated
 * `StaticLayout` Canvas views with zero WebView overhead, zero async `DiffUtil` race conditions,
 * and instant viewport zoom reflow.
 */
internal class ReaderBlockAdapter(private val palette: ReaderThemePalette, private val onLinkTapped: (String) -> Unit) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var blocks: List<RenderBlock> = emptyList()

    var currentZoom: ZoomState = ZoomState()
        private set

    @SuppressLint("NotifyDataSetChanged") // Synchronous commit avoids async DiffUtil desync with itemAnimator = null.
    fun submitBlocks(nextBlocks: List<RenderBlock>) {
        blocks = nextBlocks
        notifyDataSetChanged()
    }

    fun updateZoom(nextZoom: ZoomState) {
        if (currentZoom == nextZoom) return
        currentZoom = nextZoom
        if (blocks.isNotEmpty()) {
            notifyItemRangeChanged(0, blocks.size, PAYLOAD_ZOOM)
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
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val lp = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return when (viewType) {
            TYPE_TEXT_BLOCK -> {
                val view = StaticTextBlockView(ctx, palette, onLinkTapped).apply { layoutParams = lp }
                TextBlockHolder(view)
            }

            TYPE_CODE_BLOCK -> {
                val view = CodeBlockView(ctx, palette).apply { layoutParams = lp }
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

            else -> error("Unknown reader block viewType: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val block = blocks[position]
        when (holder) {
            is TextBlockHolder -> holder.view.bind(block, currentZoom)
            is CodeBlockHolder -> holder.view.bind(block as RenderBlock.CodeBlock, currentZoom)
            is TableBlockHolder -> holder.view.bind(block as RenderBlock.Table, currentZoom)
            is ThematicBreakHolder -> Unit
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        onBindViewHolder(holder, position)
    }

    private class TextBlockHolder(val view: StaticTextBlockView) : RecyclerView.ViewHolder(view)
    private class CodeBlockHolder(val view: CodeBlockView) : RecyclerView.ViewHolder(view)
    private class TableBlockHolder(val view: TableBlockView) : RecyclerView.ViewHolder(view)
    private class ThematicBreakHolder(val view: ThematicBreakView) : RecyclerView.ViewHolder(view)

    companion object {
        private const val TYPE_TEXT_BLOCK = 1
        private const val TYPE_CODE_BLOCK = 2
        private const val TYPE_THEMATIC_BREAK = 3
        private const val TYPE_TABLE_BLOCK = 4
        private const val PAYLOAD_ZOOM = "zoom"
    }
}
