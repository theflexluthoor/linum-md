package app.linum.feature.reader

import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.RenderBlock
import app.linum.core.model.RenderBlockNavigation
import app.linum.core.model.ZoomState
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure, JVM-testable typographic metrics and layout constants for the Reading surface.
 *
 * Follows `docs/DESIGN_SYSTEM.md`: 16 sp base body, 1.55x reading rhythm, 680 dp max measure,
 * and balanced H1–H6 visual hierarchy.
 */
object ReaderTypography {
    const val MAX_MEASURE_DP: Float = 680f
    const val HORIZONTAL_MARGIN_DP: Float = 20f
    const val MAX_VISUAL_LIST_DEPTH: Int = 6
    const val MAX_VISUAL_QUOTE_DEPTH: Int = 5
    const val CODE_SCALE_FACTOR: Float = 0.875f
    const val CODE_LINE_SPACING_MULT: Float = 1.38f
    const val CODE_TOP_SPACING_DP: Float = 8f
    const val CODE_BOTTOM_SPACING_DP: Float = 12f
    const val TABLE_TOP_SPACING_DP: Float = 10f
    const val TABLE_BOTTOM_SPACING_DP: Float = 14f
    const val MATH_TOP_SPACING_DP: Float = 8f
    const val MATH_BOTTOM_SPACING_DP: Float = 12f
    const val MATH_DISPLAY_SCALE_FACTOR: Float = 1.12f
    const val THEMATIC_BREAK_SPACING_DP: Float = 14f

    /**
     * Returns the scaled text size in `sp` for body prose at the given [zoom].
     */
    fun bodyTextSp(zoom: ZoomState): Float = LinumTokens.BASE_BODY_TEXT_SP * zoom.clampedScale

    /**
     * Returns the scaled text size in `sp` for a Markdown heading [level] (`1..6`).
     */
    fun headingTextSp(level: Int, zoom: ZoomState): Float {
        val factor = when (level) {
            1 -> 1.80f
            2 -> 1.45f
            3 -> 1.22f
            4 -> 1.10f
            5 -> 1.00f
            else -> 0.92f
        }
        return bodyTextSp(zoom) * factor
    }

    /**
     * Returns the line-height multiplier for headings (tighter than body prose for crisp titles).
     */
    fun headingLineMultiplier(level: Int): Float = if (level <= 2) 1.25f else 1.32f

    /**
     * Returns the scaled monospace text size in `sp` for fenced and indented code blocks.
     */
    fun codeTextSp(zoom: ZoomState): Float = bodyTextSp(zoom) * CODE_SCALE_FACTOR

    /**
     * Returns the scaled base font size in `sp` for display-mode LaTeX mathematical blocks.
     */
    fun mathDisplayTextSp(zoom: ZoomState): Float = bodyTextSp(zoom) * MATH_DISPLAY_SCALE_FACTOR

    /**
     * Returns `(topPaddingDp, bottomPaddingDp)` vertical rhythm for a [RenderBlock].
     */
    fun verticalSpacingDp(block: RenderBlock): Pair<Float, Float> = when (block) {
        is RenderBlock.Heading -> when (block.level) {
            1 -> 24f to 10f
            2 -> 20f to 8f
            3 -> 16f to 6f
            else -> 14f to 4f
        }

        is RenderBlock.Paragraph -> 5f to 9f

        is RenderBlock.BlockQuote -> 5f to 8f

        is RenderBlock.ListItem -> if (block.checked != null) 10f to 10f else 3f to 5f

        is RenderBlock.CodeBlock -> CODE_TOP_SPACING_DP to CODE_BOTTOM_SPACING_DP

        is RenderBlock.ThematicBreak -> THEMATIC_BREAK_SPACING_DP to THEMATIC_BREAK_SPACING_DP

        is RenderBlock.Table -> TABLE_TOP_SPACING_DP to TABLE_BOTTOM_SPACING_DP

        is RenderBlock.MathBlock -> MATH_TOP_SPACING_DP to MATH_BOTTOM_SPACING_DP
    }

    /**
     * Computes a locale-independent, GitHub-compatible lowercase anchor slug for a heading title.
     */
    fun headingSlug(title: String): String = buildString(title.length) {
        var lastWasDash = false
        for (ch in title.trim().lowercase(Locale.ROOT)) {
            when {
                ch.isLetterOrDigit() -> {
                    append(ch)
                    lastWasDash = false
                }

                ch == '-' || ch == '_' || ch.isWhitespace() -> {
                    if (isNotEmpty() && !lastWasDash) {
                        append('-')
                        lastWasDash = true
                    }
                }
            }
        }
    }.trimEnd('-')

    /**
     * Resolves an in-document heading anchor slug (supporting UTF-8 percent-encoded Unicode slugs
     * and GitHub-style `-1`, `-2` duplicate suffixes) to its block index, or `-1` if missing.
     */
    fun findHeadingBlockIndexForSlug(blocks: List<RenderBlock>, rawSlug: String): Int {
        val target = headingSlug(percentDecodeUtf8(rawSlug))
        if (target.isEmpty()) return -1
        val toc = RenderBlockNavigation.extractToc(blocks)
        val usedSlugs = HashSet<String>(toc.size)
        val baseCounts = HashMap<String, Int>(toc.size)
        for (entry in toc) {
            val base = headingSlug(entry.title)
            if (base.isEmpty()) continue
            var candidate = base
            var suffix = baseCounts.getOrDefault(base, 0)
            while (!usedSlugs.add(candidate)) {
                suffix += 1
                candidate = "$base-$suffix"
            }
            baseCounts[base] = suffix
            if (candidate == target) {
                return entry.blockIndex
            }
        }
        return -1
    }

    internal fun percentDecodeUtf8(raw: String): String {
        if ('%' !in raw) return raw
        val out = StringBuilder(raw.length)
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val hi = hexDigit(raw[i + 1])
                val lo = hexDigit(raw[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (bytes.size() > 0) {
                out.append(bytes.toByteArray().toString(Charsets.UTF_8))
                bytes.reset()
            }
            out.append(raw[i])
            i += 1
        }
        if (bytes.size() > 0) {
            out.append(bytes.toByteArray().toString(Charsets.UTF_8))
        }
        return out.toString()
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}
