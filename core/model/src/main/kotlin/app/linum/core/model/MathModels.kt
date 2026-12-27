package app.linum.core.model

/**
 * Typographic style and TeX spacing class of a leaf [MathNode.Atom], mirrored 1:1 with
 * `linum_math::MathTextStyle`.
 */
enum class MathTextStyle(val wireTag: Int) {
    NORMAL(1),
    ITALIC(2),
    BOLD(3),
    BOLD_ITALIC(4),
    MONOSPACE(5),
    SANS_SERIF(6),
    BINARY_OP(7),
    RELATION(8),
    PUNCTUATION(9)
    ;

    companion object {
        fun fromWireTag(tag: Int): MathTextStyle? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Visual presentation style of a [MathNode.Frac], mirrored 1:1 with `linum_math::FracStyle`.
 */
enum class FracStyle(val wireTag: Int) {
    AUTO(1),
    DISPLAY(2),
    TEXT(3),
    BINOM(4)
    ;

    companion object {
        fun fromWireTag(tag: Int): FracStyle? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Vector accent or enclosure drawn over, under, or around a [MathNode.Accent] body, mirrored 1:1
 * with `linum_math::AccentKind`.
 */
enum class AccentKind(val wireTag: Int) {
    HAT(1),
    BAR(2),
    UNDERLINE(3),
    VEC(4),
    TILDE(5),
    DOT(6),
    DDOT(7),
    OVERBRACE(8),
    UNDERBRACE(9),
    BOXED(10),
    DDDOT(11),
    CANCEL(12)
    ;

    companion object {
        fun fromWireTag(tag: Int): AccentKind? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Delimiter and column-alignment preset for [MathNode.Matrix], mirrored 1:1 with
 * `linum_math::MatrixKind`.
 */
enum class MatrixKind(val wireTag: Int) {
    PLAIN(1),
    PAREN(2),
    BRACKET(3),
    BRACE(4),
    PIPE(5),
    DOUBLE_PIPE(6),
    CASES(7),
    ALIGNED(8),
    GATHERED(9)
    ;

    companion object {
        fun fromWireTag(tag: Int): MatrixKind? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Immutable, depth- and node-bounded LaTeX mathematical AST parsed by Rust `linum-math` and
 * rendered natively on Android Skia `Canvas` and vector `PdfDocument`.
 */
sealed interface MathNode {
    data class Row(val items: List<MathNode>) : MathNode

    data class Atom(val text: String, val style: MathTextStyle) : MathNode

    data class Space(val widthEmHundredths: Int) : MathNode

    data class Frac(val numerator: MathNode, val denominator: MathNode, val style: FracStyle) : MathNode

    data class Sqrt(val index: MathNode?, val radicand: MathNode) : MathNode

    data class Scripts(val base: MathNode, val sub: MathNode?, val sup: MathNode?, val limits: Boolean) : MathNode

    data class BigOp(val symbol: String, val limitsInDisplay: Boolean) : MathNode

    data class Delimited(val left: String, val right: String, val body: MathNode) : MathNode

    data class Accent(val kind: AccentKind, val body: MathNode) : MathNode

    data class Matrix(val kind: MatrixKind, val rows: List<List<MathNode>>) : MathNode

    data class Fallback(val raw: String) : MathNode

    data class Tagged(val body: MathNode, val tag: MathNode, val starred: Boolean) : MathNode
}
